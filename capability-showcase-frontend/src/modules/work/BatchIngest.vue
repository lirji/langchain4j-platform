<script setup lang="ts">
import { computed, ref, onBeforeUnmount, watch } from 'vue'
import { useSessionStore } from '../../stores/session'
import { requestUuid } from '../../utils/requestUuid'
import { ingestionDuplicate, submitIngestion } from '../../api/knowledge'
import type { IngestionJobView, IngestionSubmission } from '../../types/knowledge'
import {
  DOCUMENT_ACCEPT,
  duplicateHint,
  ingestionRequestError,
  TRACKED_JOB_LIMIT,
} from '../rag/knowledgePresentation'
import { useDesk } from './desk'
import { useConfirmation } from './confirmation'
import { useKnowledgeScope } from '../rag/useKnowledgeScope'
const ask = useConfirmation(),
  session = useSessionStore()
const props = defineProps<{ allowed: boolean }>()
const emit = defineEmits<{ accepted: [job: IngestionJobView] }>()
type Row = { input: IngestionSubmission; message: string; done: boolean; unknown?: boolean }
const queue = useDesk('ingest-batch', () => ref<Row[]>([])),
  busy = ref(false),
  error = ref('')
const completed = computed(() => queue.value.filter((r) => r.done).length)
function choose(e: Event) {
  const target = e.target as HTMLInputElement,
    files = Array.from(target.files || [])
  target.value = ''
  if (!files.length) return
  if (files.length > TRACKED_JOB_LIMIT || files.some((f) => !f.size)) {
    error.value = '请选择 1 至 ' + TRACKED_JOB_LIMIT + ' 个非空文件'
    return
  }
  error.value = ''
  queue.value = files.map((file) => ({
    input: {
      file,
      documentId: 'doc-' + requestUuid(),
      documentVersion: 1,
      displayName: file.name,
      idempotencyKey: requestUuid(),
    },
    done: false,
    message: '待提交',
  }))
}
async function reset() {
  if (
    !queue.value.some((r) => r.unknown) ||
    (await ask('有文件尚未确认回执，清空后将失去原提交编号，确认清空？', '清空队列'))
  )
    queue.value = []
}
let controller: AbortController | undefined
watch(
  useKnowledgeScope(),
  () => {
    controller?.abort()
    queue.value = []
  },
  { flush: 'sync' },
)
onBeforeUnmount(() => controller?.abort())
async function send() {
  if (
    !props.allowed ||
    busy.value ||
    !(await ask(
      '按顺序提交剩余文件，可能产生解析和向量费用。回执未知的文件沿用原提交编号，已受理文件会跳过。',
      '提交剩余文件',
    ))
  )
    return
  controller = new AbortController()
  const signal = controller.signal
  busy.value = true
  try {
    for (const row of queue.value) {
      if (row.done || signal.aborted || !props.allowed) continue
      row.message = '正在提交'
      row.unknown = true
      try {
        const job = await submitIngestion(row.input, session.runContext(signal))
        if (signal.aborted) break
        row.done = true
        row.unknown = false
        row.message = '已受理 · ' + job.jobId
        emit('accepted', job)
      } catch (e) {
        if (signal.aborted) break
        const duplicate = ingestionDuplicate(e)
        row.done = !!duplicate
        row.unknown = !duplicate
        row.message = duplicate ? duplicateHint(duplicate) : ingestionRequestError(e)
      } finally {
        if (signal.aborted && row.unknown) row.message = '回执未知，请核对后沿用原提交编号'
      }
    }
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <details class="work box">
    <summary>批量上传 · 最多 {{ TRACKED_JOB_LIMIT }} 个文件</summary>
    <p>逐份新建文档，文件仅保留在本次会话。受理后请在任务区核对索引状态。</p>
    <label v-if="!queue.length"
      >选择多个文件<input
        type="file"
        :accept="DOCUMENT_ACCEPT"
        multiple
        :disabled="busy || !allowed"
        @change="choose"
    /></label>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="queue.length"
      ><progress :max="queue.length" :value="completed" /> 已处理 {{ completed }} / {{ queue.length }}
      <details v-for="r in queue" :key="r.input.documentId">
        <summary>{{ r.input.displayName }} · {{ r.message }}</summary>
        <p>{{ r.input.documentId }} · 提交编号 {{ r.input.idempotencyKey }}</p>
      </details>
      <button
        v-if="completed < queue.length"
        class="btn btn--primary"
        :disabled="busy || !allowed"
        @click="send"
      >
        提交剩余文件
      </button>
      <button class="btn btn--ghost" :disabled="busy" @click="reset">清空本次队列</button></template
    >
  </details>
</template>
