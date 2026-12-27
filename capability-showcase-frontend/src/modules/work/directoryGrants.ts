export function validGrants(values: unknown): values is string[] {
  return Array.isArray(values) && values.every(v => typeof v === 'string' && v.trim() && v === v.trim()) &&
    new Set(values).size === values.length
}

// 后端按集合返回授权，忽略顺序但不能接受重复、缺项或其他对象的回执。
export function sameGrants(actual: unknown, expected: string[]) {
  return validGrants(actual) && actual.length === expected.length && expected.every(v => actual.includes(v))
}

export function adminImpact(added: string[], permissions: Map<string, string[]>) {
  const grants = added.filter(name => permissions.get(name)?.includes('role-admin'))
  const unknown = added.filter(name => !permissions.has(name))
  const notes: string[] = []
  if (grants.length) notes.push('新增项「' + grants.join('、') + '」包含目录与配额管理权限（role-admin），请核对授权范围。')
  if (unknown.length) notes.push('「' + unknown.join('、') + '」未提供完整权限清单，无法判断是否包含管理权限。')
  return notes.join(' ')
}
