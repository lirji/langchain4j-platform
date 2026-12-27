import type { RunContext } from '../../types/api'
import { rows } from './read'
import { validFlowId } from './flowHistory'

export interface Approval {
  taskId: string
  name?: string
  summary?: string
  instanceId?: string
  assignee?: string
  priority?: string
}

// 深链、已读标记和审批意见都依赖同一个编号。必须先检查完整集合，再截取前几条。
export function validInbox(data: unknown): boolean {
  if (!Array.isArray(data)) return false
  const ids = new Set<string>()
  return data.every(row => {
    const id = row?.taskId
    if (typeof id !== 'string' || !id.trim() || id !== id.trim() || id === '.' || id === '..' || ids.has(id)) return false
    ids.add(id)
    if (row.instanceId != null && !validFlowId(row.instanceId)) return false
    return [row.assignee, row.name, row.summary].every(v => v == null || typeof v === 'string')
  })
}

export async function listApprovals(ctx: RunContext) {
  const list = await rows<Approval>('/workflow/tasks', ctx)
  if (!validInbox(list)) throw new Error('待办数据异常，请核对任务编号、流程编号和认领人后刷新。')
  return list
}
