import { ref, shallowRef, onMounted } from 'vue'
import { useSessionStore } from '../../stores/session'
import { useAbortable } from '../../composables/useAbortable'
import { taskPath } from './taskActions'
import { humanizeError } from '../../api/errors'
import { governanceJson } from '../../api/governanceTransport'
import type { RunContext } from '../../types/api'

export interface Job {
  taskId: string
  status: string
  kind: string
  createdAt: string
  updatedAt: string
  finishedAt?: string
  result?: unknown
  error?: string
}
export const statuses: Record<string, string> = {
  PENDING: '排队中',
  RUNNING: '运行中',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
}
export const active = (job: Job) => ['PENDING', 'RUNNING'].includes(job.status)
export async function rows<T>(path: string, ctx: RunContext) {
  const data = await governanceJson<T[]>(path, ctx)
  if (!Array.isArray(data)) throw new Error('列表格式异常，请刷新重试。')
  return data
}

export async function listJobs(ctx: RunContext) {
  const jobs = await rows<Job>('/async/tasks', ctx)
  const ids = new Set<string>()
  for (const job of jobs) {
    taskPath(job?.taskId)
    if (ids.has(job.taskId)) throw new Error('任务编号重复，无法核对选择，请刷新重试。')
    if (typeof job.status !== 'string' || !job.status.trim() || (job.kind != null && typeof job.kind !== 'string')) {
      throw new Error('任务数据不完整，请刷新重试。')
    }
    ids.add(job.taskId)
  }
  return jobs
}

// 每个面板各自加载，刷新和卸载时使旧响应失效。失败时不展示过期统计。
export function useRead<T>(read: (ctx: RunContext) => Promise<T>, auto = true) {
  const session = useSessionStore()
  const request = useAbortable()
  const data = shallowRef<T>()
  const busy = ref(false)
  const error = ref('')
  async function load() {
    const { signal } = request.fresh()
    error.value = ''
    data.value = undefined
    if (!session.hasCredential) {
      busy.value = false
      error.value = '请先登录'
      return
    }
    busy.value = true
    try {
      const value = await read(session.runContext(signal))
      if (!signal.aborted) data.value = value
    } catch (e) {
      if (!signal.aborted) error.value = humanizeError(e)
    } finally {
      if (!signal.aborted) busy.value = false
    }
  }
  // 切换对象时同时使旧读取失效，避免旧错误或加载状态留在新对象上。
  function reset() {
    request.abort()
    data.value = undefined
    error.value = ''
    busy.value = false
  }
  if (auto) onMounted(load)
  return { data, busy, error, load, reset }
}

const taskNames: Record<string, string> = {
  'agent.readonly': '智能体只读任务',
  'agent.readonly.run': '智能体执行',
  'agent.readonly.dag': '多步骤任务',
  'agent.readonly.dag-plan': '多步骤规划',
  'agent.readonly.analyst': '智能分析',
  'agent.readonly.process': '流程执行',
  analysis: '数据分析',
  report: '报表生成',
}
export function taskName(kind: string) {
  return taskNames[kind?.replace(/\.v\d+$/, '')] || kind || '未标明类型'
}
