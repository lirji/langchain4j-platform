export interface FlowRecord {
  id: string
  summary?: string
  outcome?: string
  started: string
  finished?: string
  reviewer?: string
  comment?: string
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
