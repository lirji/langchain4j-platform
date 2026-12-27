import type { RunContext } from '../../types/api'
import { rows } from './read'

export interface FlowRecord {
  id: string
  summary?: string
  outcome?: string
  started: string
  finished?: string
  reviewer?: string
  comment?: string
}
export const validFlowId = (id: unknown): id is string =>
  typeof id === 'string' && /^[A-Za-z0-9_-]{1,128}$/.test(id)

export async function listFlows(ctx: RunContext, query = '') {
  const records = await rows<FlowRecord>('/workflow/history' + query, ctx)
  const ids = new Set<string>()
  for (const record of records) {
    if (!validFlowId(record?.id) || ids.has(record.id)) {
      throw new Error('流程编号无效或重复，请刷新核对。')
    }
    ids.add(record.id)
  }
  return records
}

const outcomes: Record<string, string> = {
  auto: '自动受理',
  granted: '已通过',
  rejected: '已驳回',
  timeout: '超时驳回',
  WAITING_APPROVAL: '待审批',
}
export function outcomeText(row: FlowRecord) {
  return outcomes[row.outcome ?? ''] || (row.finished ? '已办结，结果未记录' : '状态未记录')
}
export function recordLink(id: string, handled = false, offset = 0) {
  return (
    '/work/history?id=' +
    encodeURIComponent(id) +
    (handled ? '&handled=true' : '') +
    (offset ? '&offset=' + offset : '')
  )
}
