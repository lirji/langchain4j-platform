<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { computed, watch, ref } from 'vue'
import { pageSize } from '../_shared/pagination'
import FlowReceipt from './FlowReceipt.vue'
import { type FlowRecord, outcomeText, recordLink } from './flowHistory'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { rows, useRead } from './read'
import { knowledgeDate } from '../rag/knowledgePresentation'
import ResultTable from '../_shared/ResultTable.vue'
const canApprove = useSessionStore().credentialMode !== 'bearer' || useAuthStore().hasScope('approve')
const props = defineProps<{ id?: string; reviewed?: boolean; position?: number }>()
const handled = computed(() => !!props.reviewed && canApprove)
const offset = computed(() => {
  const n = props.position ?? 0
  return Number.isSafeInteger(n) && n > 0 && n <= 2147483600 && n % pageSize === 0 ? n : 0
})
const { data, error, busy, load } = useRead((ctx) =>
  rows<FlowRecord>(
    '/workflow/history?handled=' + handled.value + '&offset=' + offset.value + '&limit=' + (pageSize + 1),
    ctx,
  ),
)
watch([handled, offset], load)
const list = ref<HTMLElement>()
// 收起详情或浏览器返回时，优先回到同一页的触发链接，筛选后不可见则回到列表。
watch(
  () => props.id,
  (current, previous) => {
    if (current || !previous || !list.value) return
    const origin = Array.from(list.value.querySelectorAll<HTMLElement>('[data-flow]')).find(
      (el) => el.dataset.flow === previous && el.getClientRects().length,
    )
    ;(origin ?? list.value).focus()
  },
  { flush: 'post' },
)
function listLink(reviewed: boolean, n = 0) {
  return {
    path: '/work/history',
    query: { handled: reviewed ? 'true' : undefined, offset: n || undefined },
  }
}
const records = computed(
  () =>
    data.value?.slice(0, pageSize).map((r) => ({
      流程: r.id,
      申请摘要: r.summary,
      结果: outcomeText(r),
      发起时间: knowledgeDate(r.started),
      办结时间: r.finished ? knowledgeDate(r.finished) : '—',
      审批人: r.reviewer,
      意见: r.comment,
    })) || [],
)
</script>
<template>
  <div class="work">
    <PageHeading icon="review" title="流程记录" hint="查看流程进度，打开记录核对申请与审批结果。">
      <RouterLink v-if="canApprove" to="/work/approvals">审批待办</RouterLink
      ><RouterLink v-else to="/work/access">查看我的权限</RouterLink>
    </PageHeading>
    <p v-if="reviewed && !canApprove" class="box problem">
      当前账号无权查阅已审批记录。下方仅显示本人申请。
    </p>
    <template v-else-if="id">
      <FlowReceipt :key="String(handled) + id" :id="id" :handled="handled">
        <RouterLink :to="listLink(handled, offset)">收起详情</RouterLink>
      </FlowReceipt>
    </template>
    <section ref="list" class="box stack" aria-label="流程列表" tabindex="-1">
      <div class="row">
        <button
          v-for="(t, i) in ['我的申请', '我已审批']"
          :key="t"
          :disabled="!!i && !canApprove"
          :aria-pressed="handled === !!i"
          class="btn"
          :class="handled === !!i ? 'btn--primary' : 'btn--ghost'"
          @click="$router.push(listLink(!!i))"
        >
          {{ t }}
        </button>
      </div>
      <small v-if="!canApprove">查看已审批记录需要流程审批权限。</small
      ><small>按发起时间倒序 · 我已审批仅包含启用审批人记录后本人处理的流程</small>
      <p v-if="error" class="problem">{{ error }} <button class="link" @click="load">重试</button></p>
      <p v-else-if="busy">正在查询…</p>
      <ResultTable v-else-if="records.length" :rows="records">
        <template #first="{ row }"
          ><RouterLink
            :data-flow="row.流程"
            :aria-current="id === row.流程 ? 'true' : undefined"
            :to="recordLink(String(row.流程), handled, offset)"
            >查看 · {{ row.流程 }}</RouterLink
          ></template
        >
      </ResultTable>
      <p v-else>本页暂无流程</p>
      <div class="row">
        <button
          class="btn btn--ghost"
          :disabled="busy || !offset"
          @click="$router.push(listLink(handled, offset - pageSize))"
        >
          上一页</button
        >第 {{ offset / pageSize + 1 }} 页<button
          class="btn btn--ghost"
          :disabled="busy || (data?.length ?? 0) <= pageSize"
          @click="$router.push(listLink(handled, offset + pageSize))"
        >
          下一页
        </button>
      </div>
    </section>
  </div>
</template>
