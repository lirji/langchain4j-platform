import { defineStore } from 'pinia'
import { ref, watch } from 'vue'
import { useKnowledgeScope } from '../rag/useKnowledgeScope'
import type { FormValues } from '../../utils/validation'

// 原请求仅保留在当前身份的内存里。切页或中止请求后仍可核对，不自动补发。
export const useRefundStore = defineStore('refund-receipt', () => {
  const pending = ref<FormValues | null>(null)
  watch(
    useKnowledgeScope(),
    () => {
      pending.value = null
    },
    { flush: 'sync' },
  )
  return { pending }
})

export interface FlowReceipt {
  instanceId: string
  status: 'WAITING_APPROVAL' | 'COMPLETED'
  taskId?: string | null
  deduplicated?: boolean
  reply?: string | null
}

// 查询结果必须属于本次输入的流程。不能把 HTTP 200、空对象或错误体当作申请成功。
export function flowReceipt(value: unknown, expectedId?: string): FlowReceipt | undefined {
  if (!value || typeof value !== 'object' || 'error' in value) return
  const row = value as Partial<FlowReceipt>
  if (typeof row.instanceId !== 'string' || !row.instanceId.trim() ||
      (expectedId !== undefined && row.instanceId !== expectedId) ||
      (row.status !== 'WAITING_APPROVAL' && row.status !== 'COMPLETED') ||
      (row.taskId != null && typeof row.taskId !== 'string') ||
      (row.reply != null && typeof row.reply !== 'string') ||
      (row.deduplicated != null && typeof row.deduplicated !== 'boolean')) return
  return row as FlowReceipt
}
