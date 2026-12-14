import { it, expect } from 'vitest'
import { ordered, total, average, success, valueText } from './report'
const a = { label: 'A', calls: 1, failures: 1, elapsed: 500, tokens: 0, usd: 0, priced: 0, measured: 0 }
const b = {
  label: 'B',
  calls: 9,
  failures: 0,
  elapsed: 600,
  tokens: 850,
  usd: 0.00000001,
  priced: 5,
  measured: 7,
}
it('按调用加权，保留部分上报和计价的分母', () => {
  const sum = total([a, b])
  expect(average(sum)).toBe(110)
  expect(success(sum)).toBe('90.00%')
  expect(sum).toMatchObject({ calls: 10, measured: 7, priced: 5, tokens: 850 })
  expect(valueText(sum, 'usd')).toBe('0.00000001')
})
it('空窗口不生成比率或均值', () => {
  expect(success(total([]))).toBe('—')
  expect(average({ ...a, calls: 0 })).toBe('—')
})
it('未计价及未上报与真实零值分开', () => {
  expect(valueText(a, 'usd')).toBe('未计价')
  expect(valueText(a, 'tokens')).toBe('未上报')
  expect(valueText({ ...b, usd: 0 }, 'usd')).toBe('0')
  expect(ordered([a, { ...b, usd: 0 }], 'user', 'usd')[0]?.label).toBe('B')
})
it('日期顺排，排行随指标变更，不修改快照', () => {
  const rows = [b, a]
  expect(ordered(rows, 'date', 'tokens')[0]).toBe(a)
  expect(ordered(rows, 'model', 'failures')[0]).toBe(a)
  expect(ordered(rows, 'app', 'tokens')[0]).toBe(b)
  expect(rows[0]).toBe(b)
})
