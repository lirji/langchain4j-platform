import { computed, inject, onMounted, onUnmounted, provide, ref, shallowRef, watch, type InjectionKey } from 'vue'
import { useKnowledgeScope } from '../rag/useKnowledgeScope'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { useAbortable } from '../../composables/useAbortable'
import { useRead, listJobs, rows, type Job } from './read'
import { listApprovals, type Approval } from './approvalInbox'
import { listFlows, type FlowRecord } from './flowHistory'
import type { ModelHealth } from './alerts'
import { root } from './assets'
import { checkedBudget, checkedQuota, checkedReviews, type Budget, type Quota, type Review } from './requestLimits'
import {
  approvalNotices, departmentNotices, flowNotices, jobNotices, modelNotices,
  ordered, quotaNotices, reviewNotices, type Section, type Sections, type Source,
} from './noticeSources'

const key: InjectionKey<ReturnType<typeof createFeed>> = Symbol()
export function provideFeed() {
  provide(key, createFeed())
}
export function useFeed() {
  return inject(key, null) ?? createFeed()
}

// 业务页只向当前工作台传递已核对的快照。单独挂载页面时不创建第二组通知请求和轮询。
export function useNoticeUpdates() {
  return inject(key, null)?.updates()
}

function validReceipt(result: unknown, ids: string[]): result is string[] {
  return Array.isArray(result) && new Set(result).size === result.length && result.every(id => ids.includes(id))
}

type Update = (parts: Sections) => void

function createFeed() {
  const session = useSessionStore()
  const auth = useAuthStore()
  const request = useAbortable()
  const saving = ref(false)
  const msg = ref('')
  let version = 0
  const pending: Update[] = []
  const can = (permission: string) => session.credentialMode !== 'bearer' || auth.hasScope(permission)
  const source = useRead(async (ctx) => {
    const parts: Sections = new Map()
    async function part(name: Source, get: () => Promise<Section>) {
      if (ctx.signal?.aborted) return
      try {
        parts.set(name, await get())
      } catch (e) {
        parts.set(name, { items: [], issue: name + ' · ' + humanizeError(e) })
      }
    }
    await part('配额', async () =>
      quotaNotices(checkedQuota(await governanceJson<Quota>(root + '/quota', ctx))))
    let review = false
    await part('部门配额', async () => {
      const dept = checkedBudget(await governanceJson<Budget>(root + '/departments', ctx))
      review = dept.admin && can('role-admin')
      return departmentNotices(dept)
    })
    if (review) await part('预算复核', async () =>
      reviewNotices(checkedReviews(await rows<Review>(root + '/departments/pending', ctx))))
    if (can('role-admin') || can('usage.read')) await part('模型告警', async () =>
      modelNotices(await rows<ModelHealth>(root + '/summary?group=model&days=1', ctx)))
    if (can('approve')) await part('待办', async () => approvalNotices(await listApprovals(ctx)))
    await part('审批结果', async () => flowNotices(await listFlows(ctx)))
    await part('任务', async () => jobNotices(await listJobs(ctx)))
    // 全量刷新开始后完成的操作优先。被中止的上一轮不能取走新身份的变更。
    if (!ctx.signal?.aborted) pending.splice(0).forEach(update => update(parts))
    return parts
  })
  const groups = computed(() => source.data.value && ordered(source.data.value))
  const items = computed(() => groups.value?.flatMap(group => group.items) ?? [])
  const marks = useRead(async ctx => {
    // 已读状态独立于业务来源，查询失败仍可查看通知。每批遵循服务端的 200 条上限。
    const ids = items.value.map(item => item.id)
    const found: string[] = []
    for (let start = 0; start < ids.length; start += 200) {
      const batch = ids.slice(start, start + 200)
      const result = await governanceJson<unknown>(root + '/read', ctx, 'POST', batch)
      if (ctx.signal?.aborted || !validReceipt(result, batch)) return null
      found.push(...result)
    }
    return found
  }, false)
  let reading: Promise<void> | undefined
  watch(source.data, (parts, previous) => {
    if (!parts || !items.value.length) {
      reading = undefined
      marks.reset()
      if (parts) marks.data.value = []
      return
    }
    // 只有移除事项或更新摘要时，现有已读状态仍有效。新增编号（包括新的汇总数）须核对。
    const known = new Set(previous && ordered(previous).flatMap(group => group.items.map(item => item.id)))
    if (!previous || items.value.some(item => !known.has(item.id))) reading = marks.load()
  }, { flush: 'sync' })
  const busy = computed(() => source.busy.value || marks.busy.value)
  const live = computed(() => {
    if (!groups.value || marks.busy.value) return
    const issues = groups.value.flatMap(group => group.issue ? [group.issue] : [])
    const unavailable = issues.length === groups.value.length
    const modelCoverage = source.data.value?.get('模型告警')?.coverage
    return { items: items.value, issues, modelCoverage, read: unavailable ? null : marks.data.value ?? null, unavailable }
  })
  // 后台更新跨越业务来源和已读标记两次读取。完整保留同一身份的上一帧，避免中间结果清空列表或改变筛选。
  const snapshot = shallowRef<typeof live.value>()
  const data = computed(() => snapshot.value ?? live.value)

  function apply(update: Update) {
    if (source.busy.value || saving.value) {
      pending.push(update)
    } else if (source.data.value) {
      const next = new Map(source.data.value)
      update(next)
      source.data.value = next
    }
  }

  function updates() {
    const current = version
    function sync(update: Update) {
      if (version === current && session.hasCredential) apply(update)
    }
    return {
      // 管理员查别人或其他部门时，不能把查询对象的用量放进自己的通知。
      quota(q: Quota, own: boolean) {
        sync(parts => {
          const owner = parts.get('配额')?.owner
          if (owner ? owner === q.user : own) parts.set('配额', quotaNotices(q))
        })
      },
      department(dept: Budget, own: boolean) {
        sync(parts => {
          if (own || parts.get('部门配额')?.owner === dept.department) {
            parts.set('部门配额', departmentNotices(dept))
          }
          if (!dept.admin) parts.delete('预算复核')
        })
      },
      reviews(queue: Review[]) {
        if (can('role-admin')) sync(parts => parts.set('预算复核', reviewNotices(queue)))
      },
      approvals(tasks: Approval[]) {
        if (can('approve')) sync(parts => parts.set('待办', approvalNotices(tasks)))
      },
      completed(id: string) {
        sync(parts => {
          const group = parts.get('待办')
          if (group) parts.set('待办', { ...group, items: group.items.filter(item => item.id !== 'approve:' + id) })
        })
      },
      flows(records: FlowRecord[]) {
        sync(parts => parts.set('审批结果', flowNotices(records)))
      },
      jobs(jobs: Job[]) {
        sync(parts => parts.set('任务', jobNotices(jobs)))
      },
    }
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
    if (busy.value || saving.value || !ids.length || !current?.read ||
      !validReceipt(ids, current.items.map(item => item.id))) return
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
      marks.data.value = [...new Set([...current.read, ...saved])]
    } catch (e) {
      if (!signal.aborted && data.value === current) {
        msg.value = '无法确认本次已读标记，请刷新后核对。' + humanizeError(e)
        marks.data.value = null
      }
    } finally {
      if (!signal.aborted) {
        saving.value = false
        if (pending.length) apply(parts => pending.splice(0).forEach(update => update(parts)))
      }
    }
  }
  async function refresh(background: boolean) {
    if (saving.value) return
    const previous = background ? live.value : undefined
    snapshot.value = previous
    try {
      await source.load()
      // 恢复位置和焦点前，须等这一轮已读状态确认。
      await reading
    } finally {
      if (snapshot.value === previous) snapshot.value = undefined
    }
  }
  const load = () => refresh(false)
  const scope = useKnowledgeScope()
  watch(
    scope,
    () => {
      version++
      pending.length = 0
      request.abort()
      msg.value = ''
      saving.value = false
      void load()
    },
    { flush: 'sync' },
  )
  let timer: ReturnType<typeof setInterval>
  function refreshVisible() {
    if (session.hasCredential && !document.hidden && !busy.value && !saving.value) void refresh(true)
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
  return { busy, error: source.error, data, load, updates, readKnown, isRead, attention, action, mark, saving, msg, remaining }
}
