import { governanceJson } from '../../api/governanceTransport'
import type { RunContext } from '../../types/api'
import type { Job } from './read'

// 与 ReadOnlyTaskDispatch.KINDS 对齐。旧记录和未知版本仍可查看，不推测重试能力。
const retryKinds = new Set([
  'agent.readonly.run.v1',
  ...['dag', 'dag-plan', 'analyst', 'process'].flatMap((name) =>
    [1, 2].map((version) => `agent.readonly.${name}.v${version}`),
  ),
])

export function supportsRetry(job: Job) {
  return job.status === 'FAILED' && retryKinds.has(job.kind)
}

function validId(id: unknown): id is string {
  return typeof id === 'string' && !!id.trim() && id === id.trim() && id !== '.' && id !== '..' && id.length <= 200
}

export function taskPath(id: string) {
  if (!validId(id)) throw new Error('任务标识无效')
  return '/async/tasks/' + encodeURIComponent(id)
}

// 重试可返回已有的派生任务。只有回执与原请求匹配时，才允许跳转或计入确认数。
export async function submitTaskAction(job: Job, retry: boolean, ctx: RunContext) {
  const path = taskPath(job.taskId)
  if (retry) {
    const child = await governanceJson<Job | null>(path + '/retry', ctx, 'POST')
    if (!validId(child?.taskId) || child.taskId === job.taskId || child.kind !== job.kind) return null
    return child.taskId
  }
  const receipt = await governanceJson<{ taskId: string; cancelled: boolean } | null>(path, ctx, 'DELETE')
  return receipt?.cancelled === true && receipt.taskId === job.taskId ? job.taskId : null
}
