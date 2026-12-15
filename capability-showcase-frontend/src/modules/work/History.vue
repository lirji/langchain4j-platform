<script setup lang="ts">
import { ref, computed } from 'vue'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { rows, useRead } from './read'
import { knowledgeDate } from '../rag/knowledgePresentation'
import ResultTable from '../_shared/ResultTable.vue'
const canApprove = useSessionStore().credentialMode !== 'bearer' || useAuthStore().hasScope('approve')
const handled = ref(false),
  offset = ref(0)
interface RecordRow {
  id: string
  summary: string
  outcome: string
  started: string
  finished: string
  reviewer: string
  comment: string
}
const { data, error, busy, load } = useRead((ctx) =>
  rows<RecordRow>('/workflow/history?handled=' + handled.value + '&offset=' + offset.value, ctx),
)
const names: Record<string, string> = {
  auto: '自动受理',
  granted: '已通过',
  rejected: '已驳回',
  timeout: '超时驳回',
  WAITING_APPROVAL: '待审批',
}
const records = computed(
  () =>
    data.value?.map((r) => ({
      流程: r.id,
      申请摘要: r.summary,
      结果: names[r.outcome] || r.outcome,
      发起时间: knowledgeDate(r.started),
      办结时间: r.finished ? knowledgeDate(r.finished) : '—',
      审批人: r.reviewer,
      意见: r.comment,
    })) || [],
)
function page(v: boolean, n: number) {
  handled.value = v
  offset.value = n
  void load()
}
</script>
<template>
  <div class="work">
    <header class="line">
      <h1>流程记录</h1>
      <RouterLink v-if="canApprove" to="/work/approvals">审批待办</RouterLink
      ><RouterLink v-else to="/work/access">查看我的权限</RouterLink>
    </header>
    <section class="box stack">
      <div class="row">
        <button
          v-for="(t, i) in ['我的申请', '我已审批']"
          :key="t"
          :disabled="!!i && !canApprove"
          class="btn"
          :class="handled === !!i ? 'btn--primary' : 'btn--ghost'"
          @click="page(!!i, 0)"
        >
          {{ t }}
        </button>
      </div>
      <small v-if="!canApprove">查看已审批记录需要流程审批权限。</small
      ><small>按发起时间倒序 · 我已审批仅包含启用审批人记录后本人处理的流程</small>
      <p v-if="error" class="problem">{{ error }}</p>
      <p v-else-if="busy">正在查询…</p>
      <ResultTable v-else-if="records.length" :rows="records" />
      <p v-else>本页暂无流程</p>
      <div class="row">
        <button class="link" :disabled="busy || !offset" @click="page(handled, offset - 30)">上一页</button
        >{{ offset / 30 + 1
        }}<button class="link" :disabled="busy || records.length < 30" @click="page(handled, offset + 30)">
          下一页
        </button>
      </div>
    </section>
  </div>
</template>
