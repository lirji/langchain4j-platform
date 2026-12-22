export type Task = { id: string; description: string; dependsOn: string[]; whenOutcome?: 'SUCCESS' | 'NO_DATA' }
type Graph = { tasks: Task[]; levels: Task[][]; error?: string }

export function graph(text: string): Graph {
  const invalid = (error: string): Graph => ({ tasks: [], levels: [], error })
  if (!text.trim()) return { tasks: [], levels: [] }
  let rows: unknown
  try { rows = JSON.parse(text) }
  catch { return invalid('任务 DAG 不是合法的 JSON。') }
  if (!Array.isArray(rows)) return invalid('任务 DAG 不是合法的 JSON 数组。')
  if (!rows.length || rows.length > 6) return invalid('需要 1 至 6 个子任务。')
  const tasks: Task[] = []
  const ids = new Set<string>()
  for (const row of rows) {
    // 旧版编辑器使用 goal，服务端协议的子任务字段是 description。
    const description = row?.description ?? row?.goal
    const deps = row?.dependsOn ?? []
    if (typeof row?.id !== 'string' || !row.id.trim() || ids.has(row.id.trim()))
      return invalid('任务编号不能为空或重复。')
    if (typeof description !== 'string' || ('description' in row && 'goal' in row)
      || Object.keys(row).some(key => !['id','description','goal','dependsOn','whenOutcome'].includes(key)))
      return invalid('请使用 id、description 和 dependsOn 定义子任务。')
    if (!Array.isArray(deps) || deps.some(dep => typeof dep !== 'string') || new Set(deps).size !== deps.length)
      return invalid('依赖必须是无重复的任务编号数组。')
    const id = row.id.trim()
    const whenOutcome = row.whenOutcome
    if (whenOutcome !== undefined && (deps.length !== 1 || !['SUCCESS','NO_DATA'].includes(whenOutcome)))
      return invalid('条件分支需要一个前置任务，结果只能选择 SUCCESS 或 NO_DATA。')
    tasks.push({ id, description, dependsOn: deps, ...(whenOutcome ? {whenOutcome} : {}) })
    ids.add(id)
  }
  if (tasks.some(t => t.dependsOn.some(d => !ids.has(d)))) return invalid('存在未定义的前置任务。')
  const levels: Task[][] = []
  while (ids.size) {
    const batch = tasks.filter(t => ids.has(t.id) && t.dependsOn.every(d => !ids.has(d)))
    if (!batch.length) return invalid('任务依赖形成循环，请检查前置任务。')
    levels.push(batch)
    batch.forEach(t => ids.delete(t.id))
  }
  return { tasks, levels, error: tasks.some(t => !t.description.trim()) ? '请补全任务说明。' : undefined }
}
