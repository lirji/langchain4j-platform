/** 画像服务未启用时也可能返回 HTTP 200，清除成功必须有当前租户的明确回执。 */
export function clearedCount(data: unknown, tenant?: string): number {
  const receipt = data as { tenantId?: string; removed?: number; error?: unknown } | null
  if (receipt?.error) throw new Error('长期画像服务暂不可用，未确认清除。请核实服务状态。')
  if (!tenant || receipt?.tenantId !== tenant || typeof receipt.removed !== 'number' ||
      !Number.isSafeInteger(receipt.removed) || receipt.removed < 0) {
    throw new Error('无法确认清除结果，请刷新记忆核对后再操作。')
  }
  return receipt.removed
}
