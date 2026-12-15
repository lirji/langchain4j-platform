<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { governanceJson } from '../../api/governanceTransport'
import { ApiError } from '../../api/errors'
import { useRead } from './read'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { type FlowRecord, outcomeText } from './flowHistory'
const panel = ref<HTMLElement>()
onMounted(() => panel.value?.focus())
const props = defineProps<{ id: string; handled: boolean }>()
const { data, error, busy, load } = useRead(async (ctx) => {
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
</script>
<template>
  <section class="box stack" ref="panel" tabindex="-1" aria-label="流程详情">
    <div class="line">
      <h2>{{ handled ? '我已审批' : '我的申请' }} · 流程详情</h2>
      <button class="link" :disabled="busy" @click="load">刷新详情</button>
    </div>
    <p v-if="error" role="alert" class="problem">{{ error }}</p>
    <p v-else-if="busy">正在读取流程…</p>
    <template v-else-if="data">
      <div class="line">
        <strong>{{ data.summary || '未提供摘要' }}</strong
        ><span class="state">{{ outcomeText(data) }}</span>
      </div>
      <p class="muted">流程编号 {{ data.id }}</p>
      <div class="row">
        <span>发起 {{ knowledgeDate(data.started) }}</span
        ><span v-if="data.finished">办结 {{ knowledgeDate(data.finished) }}</span
        ><small>北京时间</small>
      </div>
      <template v-if="data.finished">
        <p>审批人 · {{ data.reviewer || '未记录' }}</p>
        <p class="opinion">审批意见 · {{ data.comment || '未填写' }}</p>
      </template>
      <p v-else>尚未办结，可稍后刷新详情查看进度。</p>
    </template>
  </section>
</template>
<style scoped>
.opinion {
  white-space: pre-wrap;
}
</style>
