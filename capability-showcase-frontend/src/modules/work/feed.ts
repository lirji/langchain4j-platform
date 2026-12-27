import { onMounted, onUnmounted, watch } from 'vue'
import { computed, ref } from 'vue'
import { type FlowRecord, outcomeText, recordLink } from './flowHistory'
import { inject, provide, type InjectionKey } from 'vue'
import { useKnowledgeScope } from '../rag/useKnowledgeScope'
const key: InjectionKey<ReturnType<typeof createFeed>> = Symbol()
export function provideFeed() {
  provide(key, createFeed())
}
export function useFeed() {
  return inject(key, null) ?? createFeed()
}

import { useRead, listJobs, rows, statuses, taskName } from './read'
import { inAlarm, type ModelHealth } from './alerts'
import { root } from './assets'
import { checkedBudget, checkedQuota, checkedReviews, type Budget, type Quota, type Review } from './requestLimits'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { useAbortable } from '../../composables/useAbortable'
import { knowledgeDate } from '../rag/knowledgePresentation'
const modelLimit = 10
function createFeed() {
  const session = useSessionStore(),
    auth = useAuthStore(),
    request = useAbortable()
  const saving = ref(false),
    msg = ref('')
  interface Notice {
    id: string
    title: string
    summary: string
    at?: string
    link: string
  }
  interface Approval {
    taskId: string
    summary: string
    name: string
  }
  const { busy, error, data, load, refreshVisible: backgroundLoad } = useRead(async (ctx) => {
    let modelCoverage: { total: number; shown: number } | undefined
    const items: Notice[] = [],
      issues: string[] = []
    let loaded = 0
    async function part(name: string, get: () => Promise<void>) {
      try {
        await get()
        loaded++
      } catch (e) {
        issues.push(name + ' · ' + humanizeError(e))
      }
    }
    await part('配额', async () => {
      const q = checkedQuota(await governanceJson<Quota>(root + '/quota', ctx))
      for (const [k, used, limit] of [
        ['个人', q.userUsed, q.userLimit],
        ['租户', q.tenantUsed, q.tenantLimit],
      ] as const) {
        if (limit > 0 && used >= limit * 0.8)
          items.push({
            id:
              'limit:' +
              k +
              ':' +
              knowledgeDate(Date.now()).split(' ')[0] +
              ':' +
              limit +
              ':' +
              (used >= limit),
            title: k + '请求额度' + (used >= limit ? '已用尽' : '即将用尽'),
            summary: used + ' / ' + limit,
            link: '/work/operations#quota',
          })
      }
    })
    const today = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date())
    await part('部门配额', async () => {
      const dept = checkedBudget(await governanceJson<Budget>(root + '/departments', ctx))
      if (dept.limit > 0 && dept.used >= dept.limit * 0.8)
        items.push({
          id: 'dept:' + dept.department + ':' + today + ':' + dept.limit + ':' + (dept.used >= dept.limit),
          title: dept.used >= dept.limit ? '部门请求额度已用尽' : '部门请求额度即将用尽',
          summary: dept.department + ' · ' + dept.used + ' / ' + dept.limit,
          link: '/work/operations#department',
        })
      if (dept.admin && (session.credentialMode !== 'bearer' || auth.hasScope('role-admin'))) {
        const queue = checkedReviews(await rows<Review>(root + '/departments/pending', ctx))
        const pending = queue.filter((v) => !v.mine)
        if (pending.length)
          items.push({
            id: 'review:' + pending.at(-1)!.request.id + ':' + pending.length,
            title: '部门预算待复核',
            summary: pending.length + ' 笔申请',
            link: '/work/operations#department',
          })
      }
    })
    if (session.credentialMode !== 'bearer' || auth.hasScope('role-admin') || auth.hasScope('usage.read')) {
      await part('模型告警', async () => {
        const models = await rows<ModelHealth>(root + '/summary?group=model&days=1', ctx)
        const alerts = models.filter(inAlarm).sort((a, b) => b.failures - a.failures)
        modelCoverage = { total: alerts.length, shown: Math.min(modelLimit, alerts.length) }
        for (const m of alerts.slice(0, modelLimit))
          items.push({
            id: 'model:' + today + ':' + m.label.slice(0, 256),
            title: '模型失败率告警',
            summary: m.label + ' · 近 24 小时 ' + m.calls + ' 次调用，' + m.failures + ' 次失败',
            link: '/work/readiness?model=' + encodeURIComponent(m.label) + '#models',
          })
      })
    }
    if (session.credentialMode !== 'bearer' || auth.hasScope('approve'))
      await part('待办', async () => {
        for (const t of (await rows<Approval>('/workflow/tasks', ctx)).slice(0, 50))
          items.push({
            id: 'approve:' + t.taskId,
            title: '审批待办 · ' + t.name,
            summary: t.summary,
            link: '/work/approvals?id=' + encodeURIComponent(t.taskId),
          })
      })
    await part('审批结果', async () => {
      for (const f of await rows<FlowRecord>('/workflow/history', ctx))
        if (f.finished)
          items.push({
            at: f.finished,
            id: 'flow:' + f.id,
            title: '申请已办结 · ' + outcomeText(f),
            summary: f.summary || f.id,
            link: recordLink(f.id),
          })
    })
    await part('任务', async () => {
      for (const t of (await listJobs(ctx))
        .filter((t) => ['FAILED', 'SUCCEEDED', 'CANCELLED'].includes(t.status))
        .sort((a, b) => Date.parse(b.updatedAt) - Date.parse(a.updatedAt))
        .slice(0, 100)) {
        items.push({
          id: 'task:' + t.taskId + ':' + t.status,
          title: taskName(t.kind) + ' · ' + statuses[t.status],
          at: t.updatedAt,
          summary: t.taskId,
          link: '/work/tasks?id=' + encodeURIComponent(t.taskId),
        })
      }
    })
    // 已读状态是附加信息。查询失败仍允许打开通知，但不能把未知当作未读。
    const ids = items.map(item => item.id)
    let read: string[] | null = []
    if (ids.length) {
      try {
        const result = await governanceJson<unknown>(root + '/read', ctx, 'POST', ids)
        read = validReceipt(result, ids) ? result : null
      } catch {
        read = null
      }
    }
    // 只统计当前身份实际请求的来源，来源可能在部分写入后失败。
    const unavailable = loaded === 0 && items.length === 0
    return { items, issues, modelCoverage, read: unavailable ? null : read, unavailable }
  })
  function validReceipt(result: unknown, ids: string[]): result is string[] {
    return Array.isArray(result) && result.every(id => ids.includes(id))
  }
  const readKnown = computed(() => data.value?.read != null)
  const isRead = (id: string) => data.value?.read?.includes(id) === true
  function attention(id: string) {
    return !id.startsWith('flow:') && (!id.startsWith('task:') || id.endsWith(':FAILED'))
  }
  function action(id: string) {
    switch (id.split(':')[0]) {
      case 'approve':
        return '处理审批'
      case 'review':
        return '复核预算'
      case 'model':
        return '检查模型'
      case 'flow':
        return '查看流程'
      case 'task':
        return '查看任务'
      default:
        return '查看配额'
    }
  }
  async function mark(ids: string[]) {
    const current = data.value
    if (busy.value || saving.value || !ids.length || !current?.read) return
    const { signal } = request.fresh()
    saving.value = true
    msg.value = ''
    try {
      const saved = await governanceJson<unknown>(
        root + '/read?mark=true',
        session.runContext(signal),
        'POST',
        ids,
      )
      if (signal.aborted || data.value !== current) return
      if (!validReceipt(saved, ids) || !ids.every(id => saved.includes(id))) {
        throw new Error('已读回执与提交的通知不一致。')
      }
      // 下一次刷新以服务端返回的有效期和当前账号标记为准。
      data.value = { ...current, read: [...new Set([...current.read, ...saved])] }
    } catch (e) {
      if (!signal.aborted && data.value === current) {
        msg.value = '无法确认本次已读标记，请刷新后核对。' + humanizeError(e)
        data.value = { ...current, read: null }
      }
    } finally {
      if (!signal.aborted) saving.value = false
    }
  }
  const scope = useKnowledgeScope()
  watch(
    scope,
    () => {
      request.abort()
      msg.value = ''
      saving.value = false
      void load()
    },
    { flush: 'sync' },
  )
  let timer: ReturnType<typeof setInterval>
  function refreshVisible() {
    if (session.hasCredential && !document.hidden && !busy.value && !saving.value) void backgroundLoad()
  }
  onMounted(() => {
    timer = setInterval(refreshVisible, 60000)
    document.addEventListener('visibilitychange', refreshVisible)
  })
  onUnmounted(() => {
    clearInterval(timer)
    document.removeEventListener('visibilitychange', refreshVisible)
  })

  watch(busy, loading => {
    if (loading) msg.value = ''
  }, { flush: 'sync' })
  const remaining = computed(() => readKnown.value ? data.value!.items.filter(i => !isRead(i.id)) : [])
  return { busy, error, data, load, readKnown, isRead, attention, action, mark, saving, msg, remaining }
}
