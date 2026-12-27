<script setup lang="ts">
import { useWorkspacePermissions } from '../work/permissions'
const { can: canAccess } = useWorkspacePermissions()
import { computed, ref, watch } from 'vue'
import { root } from './assets'
import { rows, useRead } from './read'
import ResultTable from '../_shared/ResultTable.vue'
interface Run {
  agent: string
  runs: number
  succeeded: number
  retrievals: number
  matched: number
  tools: number
}
import { governanceJson } from '../../api/governanceTransport'
interface Quality {
  feedback: number
  helpful: number
  problems: number
  resolved: number
  feedbackLimited: boolean
  candidatesLimited: boolean
}
const days = ref(7)
const quality = useRead(
  (ctx) => governanceJson<Quality>('/rag/operations/quality-summary?days=' + days.value, ctx),
  false,
)
const showQuality = ref(false)
watch(days, () => {
  if (showQuality.value) void quality.load()
})
function inspect() {
  showQuality.value = true
  void quality.load()
}
const { data, error, busy, load } = useRead((ctx) =>
  rows<Run>(root + '/agent-metrics?days=' + days.value, ctx),
)
watch(days, load)
const percent = (n: number, total: number) => (total ? ((100 * n) / total).toFixed(1) + '%' : '—')
const summary = computed(() =>
  (data.value ?? []).reduce(
    (s, r) => ({
      runs: s.runs + r.runs,
      ok: s.ok + r.succeeded,
      search: s.search + r.retrievals,
      hit: s.hit + r.matched,
      tools: s.tools + r.tools,
    }),
    { runs: 0, ok: 0, search: 0, hit: 0, tools: 0 },
  ),
)
const records = computed(() =>
  (data.value ?? []).map((r) => ({
    '智能体 ID': r.agent,
    执行次数: r.runs,
    成功: r.succeeded,
    成功率: percent(r.succeeded, r.runs),
    集合检索: r.retrievals,
    命中: r.matched,
    命中率: percent(r.matched, r.retrievals),
    工具调用: r.tools,
  })),
)
</script>
<template>
  <section class="box stack">
    <div class="line">
      <h2>智能体与知识检索</h2>
      <div class="row">
        <select v-model.number="days" aria-label="执行统计范围">
          <option :value="1">近 24 小时</option>
          <option :value="7">近 7 天</option>
          <option :value="30">近 30 天</option></select
        ><button class="btn btn--ghost" :disabled="busy" @click="load">刷新执行统计</button>
      </div>
    </div>
    <div class="row">
      <button class="link" :disabled="quality.busy.value" @click="inspect">查看知识反馈效果</button>
      <small>需要知识运营权限 · 最近 {{ days }} 天，最多各取 100 条反馈和修订</small>
    </div>
    <p v-if="quality.error.value" class="problem">{{ quality.error.value }}</p>
    <p v-if="quality.busy.value" aria-busy="true">正在核对反馈与复查记录…</p>
    <section v-if="quality.data.value" class="divider">
      <p>
        反馈有帮助占比 · {{ percent(quality.data.value.helpful, quality.data.value.feedback) }}（{{
          quality.data.value.helpful
        }}
        / {{ quality.data.value.feedback }}）
      </p>
      <p>
        问题复查解决率 · {{ percent(quality.data.value.resolved, quality.data.value.problems) }}（{{
          quality.data.value.resolved
        }}
        / {{ quality.data.value.problems }}）
      </p>
      <small
        >只统计已提交反馈，含主动开启的未命中收集。关联修订发布后通过检索复查计为解决，不能推断所有对话满意度。</small
      >
      <p v-if="quality.data.value.feedbackLimited || quality.data.value.candidatesLimited" class="problem">
        样本达到上限，较早记录可能未纳入。
      </p>
    </section>
    <small
      >当前租户 · 含平台智能体调试和应用调用。仅统计升级后最近 1 万次执行，最长 30
      天。检索返回至少一条可见片段即为命中，工具统计北京时间注入和 MCP 执行尝试。</small
    >
    <p v-if="busy" class="skeleton">正在汇总执行记录…</p>
    <p v-else-if="error" class="problem">{{ error }}</p>
    <p v-else-if="!records.length" class="empty">暂无执行记录。完成调试后可查看成功率和集合检索表现。</p>
    <template v-else
      ><div class="stats">
        <div>
          执行次数<strong>{{ summary.runs }}</strong>
        </div>
        <div>
          执行成功率<strong>{{ percent(summary.ok, summary.runs) }}</strong>
        </div>
        <div>
          检索命中率<strong>{{ percent(summary.hit, summary.search) }}</strong
          ><small>{{ summary.hit }} / {{ summary.search }} 次命中</small>
        </div>
        <div>
          工具调用<strong>{{ summary.tools }}</strong>
        </div>
      </div>
      <ResultTable :rows="records" caption="智能体执行明细"
    /></template>
    <div class="row">
      <RouterLink to="/work/studio">智能体配置 →</RouterLink
      ><RouterLink v-if="canAccess('ingest')" to="/work/review">查看未解答反馈 →</RouterLink
      ><RouterLink v-if="canAccess('ingest')" to="/work/quality">检索质量评测 →</RouterLink>
    </div>
  </section>
</template>
