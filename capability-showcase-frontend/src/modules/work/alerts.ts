export interface ModelHealth {
  label: string
  calls: number
  failures: number
}
export const alarmThreshold = '近 24 小时同一模型失败至少 3 次，且失败率达到 20%'
export function inAlarm(model: ModelHealth) {
  return model.calls > 0 && model.failures >= 3 && model.failures / model.calls >= 0.2
}
