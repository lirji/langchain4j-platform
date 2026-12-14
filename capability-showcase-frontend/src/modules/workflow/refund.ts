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
