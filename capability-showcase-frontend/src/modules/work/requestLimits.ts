// 工作台请求次数。零表示不限，只有租户用量可用 -1 表示当前身份不可见。
export interface Quota {
  user: string
  tenantLimit: number
  tenantUsed: number
  userLimit: number
  userUsed: number
  admin: boolean
}
export interface Budget {
  department: string
  used: number
  limit: number
  admin: boolean
}
export interface BudgetRequest {
  department: string
  author: string
  id: string
  expected: number
  limit: number
  expires: number
}
export interface Review {
  mine: boolean
  request: BudgetRequest
}

function count(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
}
export function validLimit(value: unknown): value is number {
  return count(value) && value <= 100000000
}
export const limitLabel = (value: number) => value === 0 ? '不限' : String(value)

export function personalUsage(q: Pick<Quota, 'userUsed' | 'userLimit'>) {
  if (!count(q?.userUsed) || !validLimit(q?.userLimit)) throw new Error('个人请求配额数据不完整，请刷新核对。')
  return q
}

export function checkedQuota(q: Quota, target = '') {
  personalUsage(q)
  if (
    typeof q.user !== 'string' || !q.user.trim() || typeof q.admin !== 'boolean' ||
    !validLimit(q.tenantLimit) || (!count(q.tenantUsed) && q.tenantUsed !== -1)
  ) throw new Error('请求配额数据不完整，请刷新核对。')
  if (target && q.user !== target) throw new Error('返回的用户与查询不一致，请重新查询。')
  return q
}

export function checkedBudget(b: Budget, target = '') {
  if (
    typeof b?.department !== 'string' || typeof b.admin !== 'boolean' ||
    !count(b.used) || !validLimit(b.limit) || b.department.trim() !== b.department ||
    (!b.department && (b.limit || b.used))
  ) throw new Error('部门预算数据不完整，请刷新核对。')
  if (target && b.department !== target) throw new Error('返回的部门与查询不一致，请重新查询。')
  return b
}

export function validRequest(r: BudgetRequest) {
  return typeof r?.id === 'string' && /^[a-zA-Z0-9_-]+$/.test(r.id) &&
    typeof r.department === 'string' && !!r.department && r.department === r.department.trim() &&
    typeof r.author === 'string' && !!r.author.trim() &&
    validLimit(r.limit) && validLimit(r.expected) && r.limit !== r.expected &&
    count(r.expires) && r.expires > 0
}

export function checkedReviews(items: Review[]) {
  // 每个部门至多一笔待审。缺失归属不能默认为他人申请而开放批准操作。
  const ids = new Set<string>()
  const departments = new Set<string>()
  for (const item of items) {
    const r = item?.request
    if (typeof item?.mine !== 'boolean' || !validRequest(r) || ids.has(r.id) || departments.has(r.department)) {
      throw new Error('待复核申请数据异常，请刷新核对。')
    }
    ids.add(r.id)
    departments.add(r.department)
  }
  return items
}
