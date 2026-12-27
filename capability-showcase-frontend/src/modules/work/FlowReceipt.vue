<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { governanceJson } from '../../api/governanceTransport'
import { ApiError } from '../../api/errors'
import { useRead } from './read'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { type FlowRecord, outcomeText } from './flowHistory'
const panel = ref<HTMLElement>()
onMounted(() => panel.value?.focus())
const props = defineProps<{ id: string; handled: boolean; listed?: FlowRecord }>()
const emit = defineEmits<{ resolved: [record: FlowRecord] }>()
const { data: detail, error, busy, load } = useRead(async (ctx) => {
  if (!/^[A-Za-z0-9_-]{1,128}$/.test(props.id)) throw new Error('流程编号无效，请从列表重新选择。')
  try {
    const record = await governanceJson<FlowRecord>(
      '/workflow/history/' + props.id + '?handled=' + props.handled,
      ctx,
    )
    if (record?.id !== props.id) throw new Error('流程编号不匹配，请刷新重试。')
    return record
  } catch (e) {
    if (e instanceof ApiError && e.status === 404)
      throw new Error('当前范围未找到此流程，记录可能已清理或不属于当前账号。')
    throw e
  }
})
async function refresh() {
  if (busy.value) return
  await load()
}
// 两个请求可能乱序返回。详情必须独立校验成功，已办结记录不退回待审批。
const data = computed(() => {
  if (detail.value && !detail.value.finished && props.listed?.id === props.id && props.listed.finished)
    return props.listed
  return detail.value
})
watch(detail, (record) => {
  if (record?.finished) emit('resolved', record)
})
</script>
<template>
  <section class="box stack" ref="panel" tabindex="-1" aria-label="流程详情">
    <div class="line">
      <h2>{{ handled ? '我已审批' : '我的申请' }} · 流程详情</h2>
      <div class="row">
        <button class="link" :aria-disabled="busy" @click="refresh">
          {{ busy ? '正在刷新…' : error ? '重试详情' : '刷新详情' }}
        </button>
        <slot />
      </div>
    </div>
    <p v-if="error" role="alert" class="problem">流程 {{ id }} 读取失败。{{ error }}</p>
    <p v-else-if="busy" role="status">正在读取流程 {{ id }}…</p>
    <template v-else-if="data">
      <div class="line overview">
        <div>
          <strong>{{ data.summary || '未提供摘要' }}</strong>
          <p class="muted">流程编号 {{ data.id }}</p>
        </div>
        <span class="outcome" :data-outcome="data.outcome">{{ outcomeText(data) }}</span>
      </div>
      <p v-if="!detail?.finished && data.finished" class="muted" role="status">
        本次详情尚未同步，当前显示已核实的办结记录。
      </p>
      <ol class="progress" aria-label="流程进度（北京时间）">
        <li>
          <strong>发起申请</strong>
          <time>{{ knowledgeDate(data.started) }} 北京时间</time>
        </li>
        <li :class="{ pending: !data.finished }">
          <strong>{{ data.finished ? '流程办结' : '尚未办结' }}</strong>
          <time v-if="data.finished">{{ knowledgeDate(data.finished) }} 北京时间</time>
          <span v-else>可稍后刷新详情查看进度。</span>
        </li>
      </ol>
      <div v-if="data.finished" class="decision">
        <p>审批人 · {{ data.reviewer || '未记录' }}</p>
        <p class="opinion">审批意见 · {{ data.comment || '未填写' }}</p>
      </div>
    </template>
  </section>
</template>
<style scoped>
.overview {
  border-top: 1px solid var(--border);
  padding-top: var(--space-3);
}
.overview strong {
  font-size: var(--fs-lg);
}
.outcome {
  font-weight: 600;
  color: var(--primary);
  background: var(--primary-soft);
  padding: var(--space-1) var(--space-3);
  border-radius: var(--radius-pill);
}
.outcome[data-outcome='granted'] {
  color: var(--success);
  background: var(--success-soft);
}
.outcome:is([data-outcome='rejected'], [data-outcome='timeout']) {
  color: var(--danger);
  background: var(--danger-soft);
}
.progress {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-3);
}
.progress li {
  border-inline-start: var(--space-1) solid var(--primary);
  padding-inline-start: var(--space-3);
  display: grid;
  gap: var(--space-1);
}
.progress .pending {
  border-color: var(--border-strong);
}
.progress time,
.progress span {
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}
.decision {
  background: var(--surface-2);
  border-radius: var(--radius-sm);
  padding: var(--space-3) var(--space-4);
  display: grid;
  gap: var(--space-1);
}
.opinion {
  white-space: pre-wrap;
}
@media (max-width: 640px) {
  .progress {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
