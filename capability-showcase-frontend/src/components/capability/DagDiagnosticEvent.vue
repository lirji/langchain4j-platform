<script setup lang="ts">
import { computed } from 'vue'
import type { SseEvent } from '../../api/sse'
import { tryParseJson } from '../../utils/json'

const props = defineProps<{ event: SseEvent }>()
const roles = new Map(Object.entries({
  planner: '规划', worker: '执行', synthesis: '汇总', critic: '检查', replanner: '重新规划',
}))
const reasons = new Map(Object.entries({
  executed: '实际执行', replan_reused: '复用上轮结果', checkpoint_reused: '从检查点恢复',
  reuse_input_changed: '输入已变更', reuse_expired: '复用已过期', previous_failed: '上次执行失败',
  non_reusable_tools: '工具需重新执行', reuse_disabled: '未开启复用', no_reusable_result: '无可复用结果',
  checkpoint_incomplete: '检查点不完整', checkpoint_not_reusable: '检查点不可复用',
  checkpoint_input_changed: '检查点输入已变化', upstream_failed: '上游失败',
}))

function object(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === 'object' && !Array.isArray(value)
}
function identifier(value: unknown) {
  return typeof value === 'string' && /^[\w.:/@-]{1,160}$/.test(value) ? value : '未知'
}
function count(value: unknown) {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0 ? String(value) : '未知'
}
function duration(value: unknown) {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 ? Math.round(value) + ' ms' : '未知'
}
function cost(value: unknown) {
  if (typeof value !== 'string' && typeof value !== 'number') return '未知'
  return /^\d+(\.\d+)?([eE][+-]?\d+)?$/.test(String(value)) && Number.isFinite(Number(value))
    ? String(value) + ' USD' : '未知'
}

// 仅展示已知协议字段。诊断事件可能因重放重复出现，片段汇总以服务端为准。
const view = computed(() => {
  const envelope = tryParseJson(props.event.data)
  if (!object(envelope)) return null
  const data = object(envelope.data) ? envelope.data : envelope
  const kind = data.kind
  if (data.schemaVersion !== 1 || !['summary', 'model', 'operation'].includes(String(kind))
      || props.event.event !== 'dag-diagnostic-' + kind) return null
  const summary = kind === 'summary'
  const title = summary ? (data.resumed ? '恢复后的执行片段' : '执行片段汇总')
    : (roles.get(String(data.role)) ?? '节点') + ' · 第 ' + count(data.attempt) + ' 轮'
  const fields = new Map<string,string>()
  if (data.nodeId) fields.set('节点', identifier(data.nodeId))
  if (kind === 'operation') {
    fields.set('执行原因', reasons.get(String(data.reason)) ?? '未知')
    fields.set('排队', duration(data.queueMs))
    fields.set('执行', duration(data.executionMs))
  }
  if (kind !== 'model') fields.set('模型调用', count(data.observedModelCalls))
  if (kind === 'model') fields.set('模型', identifier(data.model))
  if (kind !== 'operation') {
    fields.set(summary ? '已知输入 Token' : '输入 Token', count(summary ? data.knownInputTokens : data.inputTokens))
    fields.set(summary ? '已知输出 Token' : '输出 Token', count(summary ? data.knownOutputTokens : data.outputTokens))
    fields.set('预估费用', cost(data.estimatedCostUsd))
  }
  const warnings: string[] = []
  if (summary) {
    if (data.historyComplete !== true) warnings.push('历史不完整')
    for (const [key, label] of [['unknownUsageCalls','用量未知'], ['unpricedCalls','缺少费率'],
      ['deliveryFailures','诊断投递失败'], ['droppedRecords','记录丢弃']] as const) {
      const n = count(data[key])
      if (n !== '0' && n !== '未知') warnings.push(label + ' ' + n + ' 次')
    }
  }
  const ids = new Map([['任务', identifier(data.centralTaskId ?? envelope.taskId)],
    ['Trace', identifier(data.traceId)], ['执行片段', identifier(data.executionId)]])
  if (data.operationId) ids.set('操作', identifier(data.operationId))
  if (data.callId) ids.set('调用', identifier(data.callId))
  return { title, status: identifier(data.status), elapsed: duration(data.durationMs), fields, ids, warnings }
})
</script>

<template>
  <section v-if="view" class="diag">
    <strong>{{ view.title }}</strong> · {{ view.status }} · {{ view.elapsed }}
    <dl>
      <div v-for="[label, value] in view.fields" :key="label"><dt>{{ label }}</dt><dd>{{ value }}</dd></div>
    </dl>
    <p v-if="view.warnings.length">{{ view.warnings.join(' · ') }}</p>
    <details>
      <summary>关联标识</summary>
      <dl><div v-for="[label, value] in view.ids" :key="label"><dt>{{ label }}</dt><dd>{{ value }}</dd></div></dl>
    </details>
  </section>
  <span v-else>无法识别该诊断事件，请检查协议版本。</span>
</template>

<style scoped>
.diag { min-width: 0; overflow-wrap: anywhere; font-size: var(--fs-sm); font-variant-numeric: tabular-nums; }
dl { display: flex; flex-wrap: wrap; gap: var(--space-2) var(--space-4); margin: var(--space-2) 0; }
dl div { min-width: 0; }
dt, summary { color: var(--text-muted); }
dd { margin: 0; font-weight: 600; }
summary { cursor: pointer; width: fit-content; }
details dl { display: grid; }
p { margin: var(--space-2) 0; color: var(--warning, currentColor); }
</style>
