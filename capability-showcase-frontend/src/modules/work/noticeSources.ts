import { knowledgeDate } from '../rag/knowledgePresentation'
import type { Job } from './read'
import { statuses, taskName } from './read'
import type { Approval } from './approvalInbox'
import type { Budget, Quota, Review } from './requestLimits'
import { type FlowRecord, outcomeText, recordLink } from './flowHistory'
import { inAlarm, type ModelHealth } from './alerts'

export interface Notice {
  id: string
  title: string
  summary: string
  at?: string
  link: string
}

export const sources = ['配额', '部门配额', '预算复核', '模型告警', '待办', '审批结果', '任务'] as const
export type Source = typeof sources[number]
export interface Section {
  items: Notice[]
  owner?: string
  issue?: string
  coverage?: { shown: number; total: number }
}
export type Sections = Map<Source, Section>

const day = () => new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date())

export function quotaNotices(q: Quota): Section {
  const items: Notice[] = []
  for (const [k, used, limit] of [
    ['个人', q.userUsed, q.userLimit],
    ['租户', q.tenantUsed, q.tenantLimit],
  ] as const) {
    if (limit > 0 && used >= limit * 0.8)
      items.push({
        id: 'limit:' + k + ':' + knowledgeDate(Date.now()).split(' ')[0] + ':' + limit + ':' + (used >= limit),
        title: k + '请求额度' + (used >= limit ? '已用尽' : '即将用尽'),
        summary: used + ' / ' + limit,
        link: '/work/operations#quota',
      })
  }
  return { owner: q.user, items }
}

export function departmentNotices(dept: Budget): Section {
  const items: Notice[] = []
  if (dept.limit > 0 && dept.used >= dept.limit * 0.8)
    items.push({
      id: 'dept:' + dept.department + ':' + day() + ':' + dept.limit + ':' + (dept.used >= dept.limit),
      title: dept.used >= dept.limit ? '部门请求额度已用尽' : '部门请求额度即将用尽',
      summary: dept.department + ' · ' + dept.used + ' / ' + dept.limit,
      link: '/work/operations#department',
    })
  return { owner: dept.department, items }
}

export function reviewNotices(queue: Review[]): Section {
  const pending = queue.filter(v => !v.mine && v.request.expires > Date.now())
  if (!pending.length) return { items: [] }
  return { items: [{
    id: 'review:' + pending.at(-1)!.request.id + ':' + pending.length,
    title: '部门预算待复核',
    summary: pending.length + ' 笔申请',
    link: '/work/operations#department',
  }] }
}

export function modelNotices(models: ModelHealth[]): Section {
  const today = day()
  const alerts = models.filter(inAlarm).sort((a, b) => b.failures - a.failures)
  const items = alerts.slice(0, 10).map(m => ({
    id: 'model:' + today + ':' + m.label.slice(0, 256),
    title: '模型失败率告警',
    summary: m.label + ' · 近 24 小时 ' + m.calls + ' 次调用，' + m.failures + ' 次失败',
    link: '/work/readiness?model=' + encodeURIComponent(m.label) + '#models',
  }))
  return { items, coverage: { shown: items.length, total: alerts.length } }
}

export function approvalNotices(tasks: Approval[]): Section {
  return { items: tasks.slice(0, 50).map(t => ({
    id: 'approve:' + t.taskId,
    title: '审批待办 · ' + (t.name || '审批'),
    summary: t.summary || t.taskId,
    link: '/work/approvals?id=' + encodeURIComponent(t.taskId),
  })) }
}

export function flowNotices(records: FlowRecord[]): Section {
  return { items: records.filter(f => f.finished).map(f => ({
    at: f.finished,
    id: 'flow:' + f.id,
    title: '申请已办结 · ' + outcomeText(f),
    summary: f.summary || f.id,
    link: recordLink(f.id),
  })) }
}

export function jobNotices(jobs: Job[]): Section {
  const items = jobs.filter(t => ['FAILED', 'SUCCEEDED', 'CANCELLED'].includes(t.status))
    .sort((a, b) => Date.parse(b.updatedAt) - Date.parse(a.updatedAt))
    .slice(0, 100)
    .map(t => ({
      id: 'task:' + t.taskId + ':' + t.status,
      title: taskName(t.kind) + ' · ' + statuses[t.status],
      at: t.updatedAt,
      summary: t.taskId,
      link: '/work/tasks?id=' + encodeURIComponent(t.taskId),
    }))
  return { items }
}

export function ordered(parts: Sections) {
  return sources.flatMap(name => parts.get(name) ?? [])
}
