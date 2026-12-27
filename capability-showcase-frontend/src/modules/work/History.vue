<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { computed, watch, ref, shallowReactive } from 'vue'
import { pageSize } from '../_shared/pagination'
import FlowReceipt from './FlowReceipt.vue'
import { type FlowRecord, outcomeText, recordLink } from './flowHistory'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { rows, useRead } from './read'
import { knowledgeDate } from '../rag/knowledgePresentation'
import ResultTable from '../_shared/ResultTable.vue'
const session = useSessionStore()
const auth = useAuthStore()
const canApprove = computed(() => session.credentialMode !== 'bearer' || auth.hasScope('approve'))
const props = defineProps<{ id?: string; reviewed?: boolean; position?: number }>()
const handled = computed(() => !!props.reviewed && canApprove.value)
const offset = computed(() => {
  if (props.reviewed && !canApprove.value) return 0
  const n = props.position ?? 0
  return Number.isSafeInteger(n) && n > 0 && n <= 2147483600 && n % pageSize === 0 ? n : 0
})
const { data, error, busy, load } = useRead((ctx) =>
  rows<FlowRecord>(
    '/workflow/history?handled=' + handled.value + '&offset=' + offset.value + '&limit=' + (pageSize + 1),
    ctx,
  ),
)
// 在当前查询范围内保留已核实的办结记录。列表与详情各自成功后才能采用同一编号的回执。
const resolved = shallowReactive(new Map<string, FlowRecord>())
function syncReceipt(record: FlowRecord) {
  if (record.id === props.id && record.finished) resolved.set(record.id, record)
}
// 列表刷新期间 data 暂时为空，不能据此删除回执。只保留本页和正在查看的流程。
watch(data, (items) => {
  if (!items) return
  const page = items.slice(0, pageSize)
  for (const id of resolved.keys()) {
    if (id !== props.id && !page.some(row => row.id === id)) resolved.delete(id)
  }
  for (const row of page) {
    if (row.finished) resolved.set(row.id, row)
  }
})
watch([handled, offset], () => {
  resolved.clear()
  void load()
})
const listed = computed(() => props.id ? resolved.get(props.id) : undefined)
const columns = ['流程', '申请摘要', '结果', '发起时间', '办结时间', '审批人', '意见']
const list = ref<HTMLElement>()
// 收起详情或浏览器返回时，优先回到同一页的触发链接，筛选后不可见则回到列表。
watch(
  () => props.id,
  (current, previous) => {
    if (previous && !data.value?.slice(0, pageSize).some(row => row.id === previous)) resolved.delete(previous)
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
    data.value?.slice(0, pageSize).map(row => resolved.get(row.id) ?? row).map((r) => ({
      流程: r.id,
      申请摘要: r.summary,
      结果: outcomeText(r),
      发起时间: knowledgeDate(r.started),
      办结时间: r.finished ? knowledgeDate(r.finished) : '—',
      审批人: r.finished ? r.reviewer : undefined,
      意见: r.finished ? r.comment : undefined,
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
      <FlowReceipt
        :key="[handled, offset, id].join(':')"
        :id="id"
        :handled="handled"
        :listed="listed"
        @resolved="syncReceipt"
      >
        <RouterLink :to="listLink(handled, offset)">收起详情</RouterLink>
      </FlowReceipt>
    </template>
    <section ref="list" class="box stack" aria-label="流程列表" tabindex="-1">
      <div class="line">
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
        <button type="button" class="btn btn--ghost" :disabled="busy" @click="load">刷新列表</button>
      </div>
      <small v-if="!canApprove">查看已审批记录需要流程审批权限。</small>
      <small>按发起时间倒序，每页 {{ pageSize }} 条。筛选、排序和导出仅作用于本页。</small>
      <small v-if="handled">仅显示启用审批人记录后由本人处理的流程。</small>
      <p v-if="error" role="alert" class="problem">
        第 {{ offset / pageSize + 1 }} 页加载失败。{{ error }} <button class="link" @click="load">重试</button>
      </p>
      <p v-else-if="busy" role="status">正在查询…</p>
      <p v-else-if="!records.length" role="status">
        {{ offset ? '本页已没有记录，可返回第一页查看最新流程。' : handled ? '暂无本人已审批的流程。' : '暂无本人发起的流程。' }}
      </p>
      <ResultTable
        v-show="records.length"
        :key="String(handled) + ':' + offset"
        :rows="records"
        :columns="columns"
        server-page
      >
        <template #first="{ row }"
          ><RouterLink
            :data-flow="row.流程"
            :aria-current="id === row.流程 ? 'true' : undefined"
            :to="recordLink(String(row.流程), handled, offset)"
            >查看 · {{ row.流程 }}</RouterLink
          ></template
        >
      </ResultTable>
      <nav class="line" aria-label="流程分页">
        <div class="row">
          <button
            class="btn btn--ghost"
            :disabled="busy || !offset"
            @click="$router.push(listLink(handled, offset - pageSize))"
          >上一页</button>
          <span role="status">第 {{ offset / pageSize + 1 }} 页</span>
          <button
            class="btn btn--ghost"
            :disabled="busy || (data?.length ?? 0) <= pageSize"
            @click="$router.push(listLink(handled, offset + pageSize))"
          >下一页</button>
        </div>
        <button
          v-if="offset"
          class="link"
          :disabled="busy"
          @click="$router.push(listLink(handled))"
        >返回第一页</button>
      </nav>
    </section>
  </div>
</template>
