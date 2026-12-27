<script setup lang="ts">
import { computed, inject, ref, watch } from 'vue'
import { routeLocationKey, routerKey } from 'vue-router'
import { root } from './assets'
import { rows, useRead } from './read'
import {
  amount,
  average,
  dimensions,
  metrics,
  ordered,
  success,
  total,
  valueText,
  type Dimension,
  type Metric,
  type Summary,
} from './report'
import ResultTable from '../_shared/ResultTable.vue'

const emit = defineEmits<{ failures: [days: number, model?: string] }>()
import AudiencePanel from './AudiencePanel.vue'
const audience = ref<InstanceType<typeof AudiencePanel>>()
function refresh() {
  void load()
  audience.value?.refresh()
}
const group = ref<Dimension>('date')
const metric = ref<Metric>('calls')
const expanded = ref(false)
const days = ref(7)
// 报表窗口与排查窗口独立。用户改为查近一天后，返回仍可恢复原来的月报。
const route = inject(routeLocationKey, null)
const router = inject(routerKey, null)
watch(() => route?.query, query => {
  if (!query) return
  days.value = query.reportDays === '1' || query.reportDays === '30' ? Number(query.reportDays) : 7
  group.value = typeof query.group === 'string' && Object.hasOwn(dimensions, query.group) ? query.group as Dimension : 'date'
  metric.value = typeof query.metric === 'string' && Object.hasOwn(metrics, query.metric) ? query.metric as Metric : 'calls'
}, { immediate: true })
watch([days, group, metric], () => {
  if (!route || !router || route.path !== '/work/operations') return
  const query = {
    ...route.query,
    reportDays: days.value === 7 ? undefined : String(days.value),
    group: group.value === 'date' ? undefined : group.value,
    metric: metric.value === 'calls' ? undefined : metric.value,
  }
  void router.replace({ query, hash: route.hash })
})
const { data, busy, error, load } = useRead((ctx) =>
  rows<Summary>(root + '/summary?group=' + group.value + '&days=' + days.value, ctx),
)
watch([days, group], load)
const sum = computed(() => total(data.value ?? []))
const sorted = computed(() => ordered(data.value ?? [], group.value, metric.value))
const bars = computed(() => (group.value === 'date' ? sorted.value : sorted.value.slice(0, 10)))
const peak = computed(() => Math.max(0, ...bars.value.map((r) => amount(r, metric.value) ?? 0)))
const details = computed(() =>
  sorted.value.map((r) => ({
    [dimensions[group.value]]: r.label,
    调用: r.calls,
    失败: r.failures,
    成功率: success(r),
    平均毫秒: average(r),
    Token: r.measured ? r.tokens : '未上报',
    计量记录: r.measured,
    估算美元: r.priced ? Number(r.usd.toPrecision(10)) : '未计价',
    计价记录: r.priced,
  })),
)
</script>
<template>
  <section class="box stack report">
    <div class="line">
      <h2>模型调用概览</h2>
      <div class="row">
        <select aria-label="统计范围" v-model.number="days">
          <option :value="1">近 24 小时</option>
          <option :value="7">近 7 天</option>
          <option :value="30">近 30 天</option>
        </select>
        <button class="btn btn--ghost" :disabled="busy" @click="refresh">刷新报表</button>
      </div>
    </div>
    <small
      >仅统计租户账本内的对话服务模型调用。账本最多保留近 30 天的 1
      万条事件。时间从查询时刻往前推，按北京时间分日，首尾可能不足一天。</small
    >
    <AudiencePanel ref="audience" :days="days" :sum="data ? sum : undefined" :summary-failed="!!error" />
    <div class="line divider">
      <div class="row">
        <button
          v-for="(name, key) in dimensions"
          :key="key"
          class="btn"
          :class="group === key ? 'btn--primary' : 'btn--ghost'"
          :aria-pressed="group === key"
          @click="group = key"
        >
          按{{ name }}
        </button>
      </div>
      <select v-model="metric" aria-label="分析指标">
        <option v-for="(name, key) in metrics" :key="key" :value="key">{{ name }}</option>
      </select>
    </div>
    <p v-if="error" role="alert" class="problem">
      {{ error }} <button class="link" @click="load">重试调用统计</button>
    </p>
    <p v-else-if="busy" role="status">正在汇总…</p>
    <p v-else-if="!sum.calls" class="empty">所选范围尚无模型调用，可扩大统计范围后重试。</p>
    <template v-else>
      <div class="figures">
        <div>
          调用次数<strong>{{ valueText(sum, 'calls') }}</strong
          ><small>平均耗时 {{ average(sum) }} 毫秒</small>
        </div>
        <div>
          成功率<strong>{{ success(sum) }}</strong
          ><button v-if="sum.failures" class="link" @click="emit('failures', days)">
            排查 {{ sum.failures }} 次失败 →</button
          ><small v-else>无失败记录</small>
        </div>
        <div>
          已上报 Token<strong>{{ valueText(sum, 'tokens') }}</strong
          ><small>{{ sum.measured }} / {{ sum.calls }} 次已上报</small>
        </div>
        <div>
          估算费用（美元）<strong>{{ valueText(sum, 'usd') }}</strong
          ><small>{{ sum.priced }} / {{ sum.calls }} 次已计价</small>
        </div>
      </div>
      <div class="line">
        <h2>{{ metrics[metric] }} · {{ group === 'date' ? '每日趋势' : dimensions[group] + '排行' }}</h2>
        <small>
          {{ group === 'date' ? '仅列有调用的日期' : '按已知值降序，最多展示前 10 项' }}
          <template v-if="bars.length < sorted.length"> · 已展示 {{ bars.length }} / {{ sorted.length }} 项</template>
        </small>
      </div>
      <small v-if="metric === 'usd' || metric === 'tokens'"
        >仅汇总已知值。分项覆盖次数见明细，费用不可用于结算。</small
      >
      <small v-if="group === 'department'"
        >按调用时的认证部门汇总，历史记录和缺少部门的调用均归入未标记。</small
      >
      <small v-if="group === 'status'">模型层记录成功或错误状态，不代表供应商返回的原始错误码。</small>
      <small v-if="group === 'model'">点击有失败记录的模型名称，按当前时间范围排查。</small>
      <small v-if="group === 'user'"
        >有调用的用户 · {{ sorted.filter((r) => r.label !== '未标记').length }} 位</small
      >
      <div class="chart" :class="{ failure: metric === 'failures' }">
        <div
          v-for="r in bars"
          :key="r.label"
          class="bar"
          :title="
            r.label +
            ' · ' +
            metrics[metric] +
            ' ' +
            valueText(r, metric) +
            ' · 成功率 ' +
            success(r) +
            ' · 平均 ' +
            average(r) +
            ' ms'
          "
        >
          <span
            ><button
              v-if="group === 'model' && r.failures"
              class="link"
              :aria-label="'排查模型 ' + r.label"
              @click="emit('failures', days, r.label)"
            >
              {{ r.label }}</button
            ><template v-else>{{ r.label }}</template></span
          >
          <div class="track">
            <i :style="{ width: (peak ? ((amount(r, metric) ?? 0) / peak) * 100 : 0) + '%' }"></i>
          </div>
          <b>{{ valueText(r, metric) }}</b>
        </div>
      </div>
      <details @toggle="expanded = ($event.target as HTMLDetailsElement).open">
        <summary>查看全部{{ dimensions[group] }}明细（{{ details.length }} 项）</summary>
        <ResultTable v-if="expanded" :key="group" :rows="details" />
      </details>
    </template>
  </section>
</template>
<style scoped>
.report {
  font-variant-numeric: tabular-nums;
}
.figures {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: var(--unit-10);
}
.figures div {
  padding: var(--space-4);
  background: var(--surface-2);
  border-radius: var(--radius);
}
.figures strong {
  display: block;
  font-size: clamp(var(--fs-lg), 2vw, var(--fs-2xl));
  line-height: 1.4;
  margin: var(--space-1) 0;
}
.chart {
  display: grid;
  gap: var(--unit-10);
  max-height: var(--scroll-medium);
  overflow: auto;
}
.bar {
  display: grid;
  grid-template-columns: minmax(var(--label-short), 22%) 1fr minmax(var(--unit-56), 20%);
  align-items: center;
  gap: var(--unit-10);
}
.bar b {
  text-align: right;
}
.track,
i {
  height: var(--unit-10);
  background: var(--surface-2);
  border-radius: var(--radius-sm);
}
i {
  display: block;
  background: var(--primary);
}
.failure i {
  background: #dc6532;
}
summary {
  cursor: pointer;
  color: var(--primary);
  font-weight: 600;
  padding: var(--unit-6) 0;
}
@media (max-width: 960px) {
  .figures {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .figures div {
    padding: var(--unit-10);
  }
  .bar {
    font-size: var(--fs-sm);
    gap: var(--unit-6);
  }
}
@media (prefers-reduced-motion: no-preference) {
  .track i {
    transition: width 0.25s ease;
  }
}
</style>
