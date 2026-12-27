import { ref, watch, type Ref } from 'vue'
import { useUiStore } from '../../stores/ui'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { listDocumentsPaged } from '../../api/knowledge'
import { list } from './assets'
import { listJobs, rows, taskName } from './read'
import { useKnowledgeScope } from '../rag/useKnowledgeScope'
interface Match {
  label: string
  path: string
  hint: string
  detail?: string
}
// 同名项优先展示短编号，尾号冲突时展示完整编号。跳转始终使用原始 ID。
function distinguish(ids: string[], id: string) {
  if (ids.length < 2) return ''
  const suffix = id.slice(-8)
  return ids.some((other) => other !== id && other.endsWith(suffix)) ? id : suffix
}

// 服务端按身份过滤，结果仅留在本次命令面板；切换身份或输入变化时取消先前搜索。
export function useWorkspaceSearch(query: Ref<string>) {
  const ui = useUiStore(),
    session = useSessionStore(),
    auth = useAuthStore()
  const hits = ref<Match[]>([]),
    message = ref(''),
    pending = ref(false),
    failed = ref(false),
    attempt = ref(0)
  watch(
    [query, () => ui.cmdkOpen, useKnowledgeScope(), attempt],
    ([raw, open], _, cleanup) => {
      hits.value = []
      message.value = ''
      pending.value = false
      failed.value = false
      const term = raw.trim()
      if (!open || !session.hasCredential || term.length < 2 || term.length > 120) return
      pending.value = true
      message.value = '正在搜索工作台…'
      const controller = new AbortController()
      const timer = setTimeout(async () => {
        const ctx = session.runContext(controller.signal)
        const requests: Promise<Match[]>[] = [
          ...(['agent', 'app', 'library'] as const).map(async (kind, i) => {
            const matches = (await list(kind, ctx, 0, term, false, 5)).slice(0, 5)
            return matches.map((v) => ({
              label: v.title,
              hint: ['智能体', '应用', '集合'][i],
              detail: [
                'v' + v.revision,
                v.mine ? '本人' : '组织共享',
                distinguish(matches.filter((row) => row.title === v.title).map((row) => row.id), v.id),
              ].filter(Boolean).join(' · '),
              path: '/work/' + ['studio', 'applications', 'libraries'][i] +
                '?term=' + encodeURIComponent(term) + '&asset=' + encodeURIComponent(v.id),
            }))
          }),
          listDocumentsPaged('tenant', 1, 5, ctx, term).then((r) =>
            r.items.slice(0, 5).map((d) => ({
              label: d.displayName,
              hint: '文档',
              detail: distinguish(r.items.slice(0, 5).filter((row) => row.displayName === d.displayName).map((row) => row.docId), d.docId) || d.category || '租户文档',
              path: '/m/rag/rag.documents.list?doc=' + encodeURIComponent(d.docId),
            })),
          ),
          listJobs(ctx).then((r) =>
            r
              .filter((j) => j.taskId.toLowerCase().includes(term.toLowerCase()))
              .slice(0, 5)
              .map((j) => ({
                label: taskName(j.kind) + ' · ' + j.taskId,
                hint: '任务',
                path: '/work/tasks?id=' + encodeURIComponent(j.taskId),
              })),
          ),
        ]
        if (session.credentialMode !== 'bearer' || auth.hasScope('approve'))
          requests.push(
            rows<{ taskId: string; name: string }>('/workflow/tasks', ctx).then((r) =>
              r
                .filter((t) => t.taskId.toLowerCase().includes(term.toLowerCase()))
                .slice(0, 5)
                .map((t) => ({
                  label: (t.name || '审批') + ' · ' + t.taskId,
                  hint: '审批',
                  path: '/work/approvals?id=' + encodeURIComponent(t.taskId),
                })),
            ),
          )
        const results = await Promise.allSettled(requests)
        if (controller.signal.aborted) return
        hits.value = results.flatMap((r) => (r.status === 'fulfilled' ? r.value : []))
        const failures = results.filter((r) => r.status === 'rejected').length
        pending.value = false
        failed.value = failures > 0
        message.value = failures === results.length
          ? '业务数据暂时无法查询'
          : failures ? '部分来源不可用，仅展示可读取的结果' : ''
      }, 350)
      cleanup(() => {
        clearTimeout(timer)
        controller.abort()
      })
    },
    { flush: 'sync' },
  )
  return { hits, message, pending, failed, retry: () => attempt.value++ }
}
