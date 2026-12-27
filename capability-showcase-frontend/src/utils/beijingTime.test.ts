import { expect, it } from 'vitest'
import { beijingTime } from './beijingTime'

it('北京时间按零点换日，保留时间戳零值', () => {
  expect(beijingTime('2026-12-26T16:00:01Z')).toBe('2026/12/27 00:00:01（北京时间）')
  expect(beijingTime(0)).toBe('1970/01/01 08:00:00（北京时间）')
  expect(beijingTime(null)).toBe('未提供')
  expect(beijingTime('invalid')).toBe('时间不可用')
})
