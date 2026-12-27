import { defineStore } from 'pinia'
import { ref, watch } from 'vue'
import { useKnowledgeScope } from '../rag/useKnowledgeScope'
import type { FormValues } from '../../utils/validation'
import { validFlowId } from '../work/flowHistory'

export interface RefundReceipt {
  instanceId: string
  taskId?: string | null
  status?: 'WAITING_APPROVAL' | 'PENDING_APPROVAL' | 'COMPLETED'
  deduplicated?: boolean
  reply?: string | null
}

// 发起接口应给出可核对的状态。旧版原单查询只返回实例号时，仅确认申请存在。
export function refundReceipt(value: unknown, lookup = false): RefundReceipt | null {
  const result = value as Partial<RefundReceipt> | null
  if (!validFlowId(result?.instanceId) ||
    (result.deduplicated != null && typeof result.deduplicated !== 'boolean') ||
    (result.reply != null && typeof result.reply !== 'string')) return null
  if (result.status === 'WAITING_APPROVAL' || result.status === 'PENDING_APPROVAL') {
    if (!validFlowId(result.taskId)) return null
  } else if (result.taskId != null || (result.status !== 'COMPLETED' && !(lookup && result.status == null))) {
    return null
  }
  return result as RefundReceipt
}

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
