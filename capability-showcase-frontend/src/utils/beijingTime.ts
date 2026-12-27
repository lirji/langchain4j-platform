const formatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai',
  hourCycle: 'h23',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
})

/** 浏览器时区不能改变审核与运行记录的日界。只转换显示值。 */
export function beijingTime(value?: string | number | null): string {
  if (value == null || value === '') return '未提供'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? '时间不可用' : formatter.format(date) + '（北京时间）'
}
