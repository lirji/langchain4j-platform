export interface Summary {
  label: string
  calls: number
  failures: number
  tokens: number
  measured: number
  priced: number
  usd: number
  elapsed: number
}

export const dimensions = {
  date: '日期',
  model: '模型',
  app: '应用',
  user: '用户',
  status: '状态码',
  department: '部门',
}
export type Dimension = keyof typeof dimensions
export const metrics = { calls: '调用次数', usd: '估算费用（美元）', tokens: 'Token', failures: '失败次数' }
export type Metric = keyof typeof metrics

export function total(rows: Summary[]): Summary {
  return rows.reduce(
    (sum, r) => {
      sum.calls += r.calls
      sum.failures += r.failures
      sum.elapsed += r.elapsed
      sum.measured += r.measured
      sum.priced += r.priced
      if (r.measured) sum.tokens += r.tokens
      if (r.priced) sum.usd += r.usd
      return sum
    },
    { label: '合计', calls: 0, failures: 0, tokens: 0, measured: 0, priced: 0, usd: 0, elapsed: 0 },
  )
}

export function success(r: Summary) {
  return r.calls ? (((r.calls - r.failures) * 100) / r.calls).toFixed(2) + '%' : '—'
}
export function average(r: Summary) {
  return r.calls ? Math.round(r.elapsed / r.calls) : '—'
}
export function amount(r: Summary, m: Metric) {
  if ((m === 'usd' && !r.priced) || (m === 'tokens' && !r.measured)) return null
  return r[m]
}
export function valueText(r: Summary, m: Metric) {
  const n = amount(r, m)
  if (n == null) return m === 'usd' ? '未计价' : '未上报'
  return n.toLocaleString('zh-CN', { maximumSignificantDigits: 10 })
}
export function ordered(rows: Summary[], group: Dimension, metric: Metric) {
  return rows
    .filter((r) => r.calls > 0)
    .sort((a, b) =>
      group === 'date'
        ? a.label.localeCompare(b.label)
        : (amount(b, metric) ?? -1) - (amount(a, metric) ?? -1) || a.label.localeCompare(b.label),
    )
}
