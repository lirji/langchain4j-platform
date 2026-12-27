<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRead } from './read'
import { governanceJson } from '../../api/governanceTransport'
import { root } from './assets'
import type { Summary } from './report'
import { useDesk } from './desk'
const props = defineProps<{ days: number; sum?: Summary; summaryFailed: boolean }>()
type Audience = {
  active: number
  previous: number
  returning: number
  firstSeen: number
  calls: number
  failures: number
  elapsed: number
  capped: boolean
}
const { data, busy, error, load } = useRead(
  (ctx) => governanceJson<Audience>(root + '/audience?days=' + props.days, ctx),
  props.days <= 15,
)
watch(
  () => props.days,
  () => {
    if (props.days <= 15) void load()
  },
)
const threshold = useDesk('threshold', () => ref({ failure: 5, slow: 5000, cost: 100 }))
const alerts = computed(() => {
  const r = props.sum,
    t = threshold.value
  if (!r?.calls) return []
  return [
    t.failure > 0 && (r.failures * 100) / r.calls >= t.failure ? '失败率达到 ' + t.failure + '%' : '',
    t.slow > 0 && r.elapsed / r.calls >= t.slow ? '平均耗时达到 ' + t.slow + ' ms' : '',
    t.cost > 0 && r.priced && r.usd >= t.cost ? '已计价部分达到 $' + t.cost : '',
  ].filter(Boolean)
})
defineExpose({
  refresh: () => {
    if (props.days <= 15) void load()
  },
})
</script>
<template>
  <section class="stack divider">
    <div class="line">
      <h2>用户活跃与预警</h2>
      <small>按调用用户去重 · 对比前一等长时段</small>
    </div>
    <p v-if="days > 15">账本保留期不足以比较两个 30 天时段，请选择近 7 天或 24 小时。</p>
    <p v-else-if="busy" aria-busy="true">汇总活跃用户…</p>
    <p v-else-if="error" class="problem">
      {{ error }} <button class="link" @click="load">重试活跃统计</button>
    </p>
    <template v-else-if="data && Number.isInteger(data.active)">
      <div class="audience">
        <div>
          活跃用户<b>{{ data.active }}</b
          ><small
            >上期 {{ data.previous }} ·
            {{
              data.previous
                ? (((data.active - data.previous) * 100) / data.previous).toFixed(1) + '%'
                : '暂无环比'
            }}</small
          >
        </div>
        <div>
          账本首次出现<b>{{ data.firstSeen }}</b
          ><small>非注册人数</small>
        </div>
        <div>
          上期用户留存<b>{{
            data.previous ? ((data.returning * 100) / data.previous).toFixed(1) + '%' : '—'
          }}</b
          ><small>回访 {{ data.returning }} 人</small>
        </div>
        <div>
          人均调用<b>{{ data.active ? (data.calls / data.active).toFixed(1) : '—' }}</b
          ><small>次 / 活跃用户</small>
        </div>
      </div>
      <p v-if="data.capped" class="problem">已达到一万条记录上限，实际覆盖期可能较短。</p></template
    >
    <details>
      <summary>
        本次会话预警阈值 ·
        <span role="status">{{
          summaryFailed ? '调用统计不可用，无法判断' : !sum ? '正在计算…' : alerts.length + ' 项提醒'
        }}</span>
      </summary>
      <div class="row">
        <label>失败率 % <input type="number" min="0" max="100" v-model.number="threshold.failure" /></label>
        <label>平均毫秒 <input type="number" min="0" v-model.number="threshold.slow" /></label>
        <label>估算美元 <input type="number" min="0" v-model.number="threshold.cost" /></label>
      </div>
      <small>随报表刷新，设为 0 可关闭。缺少计价的调用不参与费用判断。</small>
    </details>
    <p v-if="alerts.length" role="status" class="problem">{{ alerts.join(' · ') }}</p>
  </section>
</template>
<style scoped>
.audience {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(var(--field-medium), 100%), 1fr));
  gap: var(--unit-10);
}
.audience div {
  border: 1px solid var(--border);
  padding: var(--space-4);
  border-radius: var(--radius-lg);
}
.audience b {
  display: block;
  font-size: var(--type-section);
  font-variant-numeric: tabular-nums;
}
input {
  width: var(--field-short);
}
</style>
