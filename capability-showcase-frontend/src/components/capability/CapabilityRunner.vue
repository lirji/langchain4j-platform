<script setup lang="ts">
import { executionShortcut } from '../../utils/executionShortcut'
import { computed, nextTick, onMounted, ref, toRef, watch } from 'vue'
import { RouterLink } from 'vue-router'
import type { Capability, ParamSpec } from '../../types/catalog'
import type { FormValues } from '../../utils/validation'
import { requestUuid } from '../../utils/requestUuid'
import { useSessionStore } from '../../stores/session'
import { useHistoryStore } from '../../stores/history'
import { useBreakpoint } from '../../composables/useBreakpoint'
import { useCapabilityRun } from '../../composables/useCapabilityRun'
import { executionGate } from '../../utils/gate'
import { toCurl } from '../../utils/curl'
import { tryParseJson } from '../../utils/json'
import { scrollIntoMain } from '../../utils/scroll'
import CapabilityHeader from './CapabilityHeader.vue'
import DynamicForm from '../form/DynamicForm.vue'
import ResponseViewer from './ResponseViewer.vue'
import SseConsole from './SseConsole.vue'
import SseStageConsole from './SseStageConsole.vue'
import SseEventTimeline from './SseEventTimeline.vue'
import CopyButton from '../common/CopyButton.vue'

import { useModuleDirectory } from '../../modules/_shared/moduleDirectory'
import WorkflowTask from '../../modules/workflow/WorkflowTask.vue'
import { flowReceipt, refundReceipt, type RefundReceipt, useRefundStore } from '../../modules/workflow/refund'
import { recordLink } from '../../modules/work/flowHistory'
import { governanceJson } from '../../api/governanceTransport'
import { buildJsonBody } from '../../api/client'
import { useAbortable } from '../../composables/useAbortable'
import { ApiError } from '../../api/errors'

import { deleteAction, useDeleteConfirmation } from '../../composables/useDeleteConfirmation'
import {useConfirmation} from '../../modules/work/confirmation'
const ask=useConfirmation()
const props = defineProps<{ cap: Capability; taskId?: string; initialFlowId?: string; workflowTask?: boolean; compact?: boolean; settledRefundId?: string }>()
const refund = useRefundStore()
const lookup = useAbortable()
const receiptNote = ref('')
const receipt = ref<RefundReceipt | null>(null)
const receiptPanel = ref<HTMLElement>()
const checkButton = ref<HTMLButtonElement>()
const receiptState = computed(() => {
  if (refund.pending) return '申请结果待确认'
  if (receipt.value && (receipt.value.status === 'COMPLETED' || receipt.value.instanceId === props.settledRefundId)) return '申请已办结'
  if (receipt.value?.taskId) return '申请已受理，等待审批'
  return '已确认原申请'
})

// 表单可能高于手机可视区。焦点只跟随原操作，用户已转去编辑其他内容时不抢回。
async function revealReceipt(trigger: Element | null) {
  await nextTick()
  const panel = receiptPanel.value
  const active = document.activeElement
  if (!panel || (active && active !== trigger && active !== document.body)) return
  const target = checkButton.value ?? panel.querySelector('a') ?? panel
  target.focus({ preventScroll: true })
  const rect = panel.getBoundingClientRect()
  const frame = panel.closest('main')?.getBoundingClientRect()
  if (rect.top < (frame?.top ?? 0) || rect.bottom > (frame?.bottom ?? innerHeight)) {
    scrollIntoMain(panel, { behavior: 'auto' })
  }
}
const checking = ref(false)
const isRefund = computed(() => props.cap.id === 'workflow.refund.start')
async function checkReceipt() {
  const original = refund.pending
  if (!original || checking.value || !session.hasCredential || run.running.value) return
  const { signal } = lookup.fresh()
  const trigger = document.activeElement
  checking.value = true
  receiptNote.value = ''
  try {
    const data = await governanceJson<unknown>('/workflow/refund/receipt',
      session.runContext(signal), 'POST', buildJsonBody(props.cap.params, original))
    if (signal.aborted || original !== refund.pending) return
    const found = refundReceipt(data, true)
    if (!found) throw new Error()
    receipt.value = found
    refund.pending = null
    run.reset()
    emit('result', { cap: props.cap, data: found, status: 200 })
  } catch (e) {
    if (signal.aborted || original !== refund.pending) return
    receiptNote.value = e instanceof ApiError && e.status === 409
      ? '原申请参数不符，请联系管理员核对。' : '暂未确认原申请，请稍后再次核对，避免重复发起。'
  } finally {
    checking.value = false
  }
  await revealReceipt(trigger)
}
const emit = defineEmits<{ busy: [running: boolean]; result: [payload: { cap: Capability; data: unknown; status: number | null }] }>()

const session = useSessionStore()
const history = useHistoryStore()
const capRef = toRef(props, 'cap')
const run = useCapabilityRun(capRef)
watch(run.running, running => emit('busy', running), { flush: 'sync' })

const values = ref<FormValues>({})
// 深链只在流程编号变化时回填。切换同一路径的开发者视图不能用旧地址覆盖手改的编号。
watch(() => props.initialFlowId, id => {
  if (props.cap.id !== 'workflow.instances.get' || id == null) return
  run.reset()
  values.value = { instanceId: id }
}, { immediate: true })
const formRef = ref<InstanceType<typeof DynamicForm> | null>(null)
const confirmed = ref(false)
const { confirmDelete, checking: verifying, issue } = useDeleteConfirmation()
const deletion = computed(() => props.cap.method === 'DELETE' ? deleteAction(props.cap.id, values.value) : null)
watch([values, capRef], () => { confirmed.value = false; issue.value = '' })
const showCurl = ref(false)
const { isPhone } = useBreakpoint()
const resEl = ref<HTMLElement>()
useModuleDirectory()?.track(resEl, () => ['success', 'error', 'done'].includes(run.phase.value))

const internalOnly = computed(() => props.cap.state === 'display-only' && !!props.cap.unavailableReason)
const isDanger = computed(() => !props.cap.executableByDefault && !internalOnly.value)
const gate = computed(() => {
  // 合并凭证模式 + 有效 scopes：Bearer 缺 scope 精确禁用，api-key 保持 unknown（反应式提示）。
  const pc = session.permissionContext()
  return executionGate(props.cap, {
    hasApiKey: session.hasCredential,
    confirmed: confirmed.value,
    credentialMode: pc.credentialMode,
    effectiveScopes: pc.effectiveScopes,
  })
})
const curlText = computed(() => toCurl(props.cap, values.value, { edgeBaseUrl: session.edgeBaseUrl }))

/** 能否载入示例：有整体 example，或任一参数带 defaultValue / example。 */
const canLoadExample = computed(
  () =>
    !!props.cap.example ||
    props.cap.params.some(
      (p) => p.example != null || (p.defaultValue !== undefined && p.defaultValue !== null),
    ),
)

/** 示例预设：优先 examples[]（多示例 chip），否则退化为单个 example，无则空。 */
const presets = computed(() => {
  const list = props.cap.examples
  if (Array.isArray(list) && list.length) {
    return list.filter((e) => e && typeof e.body === 'string')
  }
  if (props.cap.example) return [{ label: '载入示例', body: props.cap.example }]
  return []
})
/** 多于一个预设时渲染 chip 行；否则沿用单个「载入示例」按钮。 */
const hasMultiplePresets = computed(() => presets.value.length > 1)

/** 把参数级默认 / 示例 + 请求体（JSON 字符串，缺省取 cap.example）合并为一组表单值（仅回填，不改 run）。 */
function buildExampleValues(bodyJson?: string): FormValues {
  const next: FormValues = { ...values.value }
  for (const p of props.cap.params) {
    if (p.type === 'file') continue // 文件无法程序化回填
    if (p.example != null) next[p.name] = coerceForField(p, p.example)
    else if (p.defaultValue !== undefined && p.defaultValue !== null) next[p.name] = p.defaultValue
  }
  const parsed = tryParseJson(bodyJson ?? props.cap.example)
  if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
    const body = parsed as Record<string, unknown>
    for (const p of props.cap.params) {
      if (p.type === 'file') continue
      if (Object.prototype.hasOwnProperty.call(body, p.name)) {
        next[p.name] = coerceForField(p, body[p.name])
      }
    }
  }
  return next
}

/** JSON/array/object 字段的表单模型是字符串；其余原样。 */
function coerceForField(p: ParamSpec, value: unknown): unknown {
  if (p.type === 'json' || p.type === 'array' || p.type === 'object') {
    if (typeof value === 'string') return value
    try {
      return JSON.stringify(value, null, 2)
    } catch {
      return String(value)
    }
  }
  return value
}

function loadExample(bodyJson?: string): void {
  if (bodyJson === undefined && !canLoadExample.value) return
  values.value = buildExampleValues(bodyJson)
}

/** 点选某个命名预设：把其请求体载入表单。 */
function loadPreset(preset: { body: string }): void {
  loadExample(preset.body)
}

function newHistoryId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `h-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
}

// 执行结束（成功/失败/中断）后写一条内存历史。用 watch 捕获终态，
// 兼容一次性调用与 SSE（后者 run() 在流开始即返回，终态稍后到达）。
let pendingRecord = false
let recordSnapshot: FormValues = {}

watch(
  () => run.phase.value,
  (phase) => {
    const terminal =
      phase === 'success' || phase === 'done' || phase === 'error' || phase === 'aborted'
    if (!terminal || !pendingRecord) return
    pendingRecord = false
    history.record({
      id: newHistoryId(),
      capId: props.cap.id,
      method: props.cap.method,
      path: props.cap.path,
      status: run.httpStatus.value,
      elapsedMs: run.elapsedMs.value,
      traceId: run.traceId.value,
      at: Date.now(),
      params: recordSnapshot,
      ok: phase === 'done' || (phase === 'success' && (!isRefund.value || !!refundReceipt(run.result.value?.data))),
    })
  },
)

/** 手机档执行后把响应区滚入视口（只滚 .app-main，不碰 overflow:hidden 的壳层）。 */
function scrollResponseIntoView(): void {
  scrollIntoMain(resEl.value)
}

async function execute(): Promise<void> {
  if (verifying.value || run.running.value || !gate.value.allowed || (isRefund.value && refund.pending)) return
  const errs = formRef.value?.validate() ?? {}
  if (Object.keys(errs).length > 0) return
  const trigger = document.activeElement
  const original = values.value
  const capId = props.cap.id
  const target = deletion.value ? await confirmDelete(capId, original) : undefined
  if ((deletion.value && !target) || values.value !== original || props.cap.id !== capId) return
  recordSnapshot = { ...original }
  if (capId === 'workflow.tasks.complete' && !(await ask(
    '确认' + (recordSnapshot.approved ? '通过' : '驳回') + '任务 ' + recordSnapshot.taskId +
    '？\n审批意见：' + (recordSnapshot.comment || '未填写'),
    recordSnapshot.approved ? '确认通过' : '确认驳回'))) return
  if(props.cap.id!==capId||!gate.value.allowed||run.running.value)return
  if (isRefund.value) {
    receiptNote.value = ''
    receipt.value = null
    if (!String(recordSnapshot.dedupeId ?? '').trim()) {
      recordSnapshot.dedupeId = requestUuid()
      // 同一表单再次提交沿用原标识，避免成功响应后连点产生第二笔申请。
      values.value = { ...recordSnapshot }
    }
    refund.pending = recordSnapshot
  }
  const attempt = refund.pending
  pendingRecord = true
  const result = run.run(recordSnapshot, { confirmed: confirmed.value, deletion: target })
  confirmed.value = false
  await result
  if (isRefund.value) {
    if (attempt !== refund.pending) return
    // HTTP 成功但回执缺失时仍锁定原申请，避免开放第二次写入。
    if (run.phase.value === 'success') {
      receipt.value = refundReceipt(run.result.value?.data)
      if (!receipt.value) receiptNote.value = '返回的流程编号或状态不完整，请核对原申请回执。'
    }
    if (receipt.value || [400, 401, 403, 422, 429].includes(run.httpStatus.value ?? 0)) refund.pending = null
    if (refund.pending || receipt.value) {
      await revealReceipt(trigger)
      if (!receipt.value) return
    }
  }
  if (isPhone.value && !props.workflowTask && !receipt.value) scrollResponseIntoView()
  if (run.phase.value === 'success' && run.result.value) {
    emit('result', {
      cap: props.cap,
      data: run.result.value.data,
      status: run.result.value.status,
    })
  }
}

// 历史抽屉「重放」写入 pendingReplay 并跳转；本组件挂载时消费回填，形成闭环。
// 详情页对每个能力用 :key=cap.id 重挂载，故 onMounted 亦覆盖能力切换。
onMounted(() => {
  const replay = history.consumeReplay(props.cap.id)
  if (replay) values.value = { ...replay }
  if (props.taskId) values.value = { ...values.value, taskId: props.taskId }
  if (isRefund.value && refund.pending) values.value = { ...refund.pending }
})

async function releaseReceipt() {
  const pending = refund.pending
  if (!pending || checking.value) return
  if (!(await ask('原申请可能已经生效。确认已人工核实，结束核对并清空当前表单？', '结束核对并清空')) ||
      refund.pending !== pending || checking.value) return
  refund.pending = null
  resetWorkflow()
}
function resetWorkflow() {
  run.reset()
  receiptNote.value = ''
  values.value = {}
  receipt.value = null
}

function onKeydown(e: KeyboardEvent): void {
  const action = executionShortcut(e, run.running.value)
  if (action === 'run') void execute()
  if (action === 'stop') run.abort()
}
</script>

<template>
  <WorkflowTask v-if="workflowTask" v-model="values" :cap="cap" :gate="gate" :run="run"
    :verified="receipt" :settled-refund-id="settledRefundId" :checking="checking" :receipt-note="receiptNote"
    @submit="execute" @check="checkReceipt" @release="releaseReceipt" @reset="resetWorkflow">
    <template #technical>
      <CapabilityHeader :cap="cap" />
      <CopyButton :text="curlText" compact />
      <pre class="runner__curl-code">{{ curlText }}</pre>
      <ResponseViewer v-if="run.phase.value !== 'idle' && (run.phase.value !== 'success' || receipt ||
        (!isRefund && flowReceipt(run.result.value?.data, String(values.instanceId))))" :phase="run.phase.value"
        :data="run.result.value?.data" :text="run.result.value?.text" :http-status="run.httpStatus.value"
        :trace-id="run.traceId.value" :elapsed-ms="run.elapsedMs.value" :error="run.errorMessage.value" />
    </template>
  </WorkflowTask>
  <div v-else class="runner" :class="{ 'page page--wide': !compact }" @keydown="onKeydown">
    <CapabilityHeader v-if="!compact" :cap="cap" />

    <div class="runner__grid">
      <!-- 请求区 -->
      <section class="runner__pane runner__req" aria-label="请求参数">
        <h2 class="runner__h">{{ compact ? cap.title : '请求' }}</h2>
        <p v-if="compact && !gate.allowed && gate.reason" class="runner__reason" role="status">
          {{ gate.reason }}
        </p>
        <DynamicForm ref="formRef" v-model="values" :params="cap.params" :id-prefix="cap.id" />

        <template v-if="isRefund">
          <p class="refund-hint">幂等 ID 留空时会自动生成。确认上一笔结果后，清空 ID 可发起新申请。</p>
          <div
            v-if="!run.running.value && (refund.pending || receipt)"
            ref="receiptPanel"
            class="refund-receipt"
            :class="{ 'refund-receipt--pending': refund.pending }"
            tabindex="-1"
          >
            <strong role="status">{{ receiptState }}</strong>
            <template v-if="refund.pending">
              <p>幂等 ID · <code>{{ refund.pending.dedupeId }}</code></p>
              <p>核对时使用原申请内容，当前修改不会提交。</p>
              <p v-if="receiptNote" role="alert">{{ receiptNote }}</p>
              <div class="refund-receipt__actions">
                <button
                  ref="checkButton"
                  type="button"
                  class="btn btn--primary"
                  :disabled="checking || !session.hasCredential"
                  @click="checkReceipt"
                >{{ checking ? '正在核对…' : '核对原申请回执' }}</button>
                <button type="button" class="btn btn--ghost" :disabled="checking" @click="releaseReceipt">结束核对</button>
              </div>
            </template>
            <template v-else-if="receipt">
              <p>流程 {{ receipt.instanceId }}<template v-if="receipt.deduplicated"> · 已匹配原申请</template></p>
              <RouterLink :to="recordLink(receipt.instanceId)">查看流程记录 →</RouterLink>
            </template>
          </div>
        </template>
        <div class="runner__actions">
          <template v-if="run.running.value">
            <button type="button" class="btn btn--danger" @click="run.abort()">停止 (Esc)</button>
          </template>
          <template v-else>
            <label v-if="isDanger" class="runner__confirm">
              <input v-model="confirmed" type="checkbox" />
              我已知晓这是破坏性操作
            </label>
            <button
              v-if="isDanger"
              type="button"
              class="btn btn--danger"
              :disabled="!gate.allowed || verifying"
              @click="execute"
            >
              {{ deletion?.label || '危险执行' }}
            </button>
            <button
              v-else
              type="button"
              class="btn"
              :class="deletion ? 'btn--danger' : run.isSse.value ? 'btn--stream' : 'btn--primary'"
              :disabled="!gate.allowed || verifying || (isRefund && !!refund.pending)"
              @click="execute"
            >
              {{ deletion ? deletion.label : run.isSse.value ? '开始流式 ⌘⏎' : '执行 ⌘⏎' }}
            </button>
            <button type="button" class="btn btn--ghost" @click="showCurl = !showCurl">
              {{ showCurl ? '隐藏' : '预览' }} curl
            </button>
            <button
              v-if="!hasMultiplePresets"
              type="button"
              class="btn btn--ghost"
              :disabled="!canLoadExample"
              title="用目录示例 / 默认值填充表单"
              @click="loadExample()"
            >
              载入示例
            </button>
          </template>
        </div>

        <div
          v-if="!run.running.value && hasMultiplePresets"
          class="runner__presets"
          role="group"
          aria-label="示例预设"
        >
          <span class="runner__presets-label">示例：</span>
          <button
            v-for="(p, i) in presets"
            :key="i"
            type="button"
            class="btn btn--ghost btn--chip"
            :title="p.description || '一键把此示例载入表单'"
            @click="loadPreset(p)"
          >
            {{ p.label }}
          </button>
        </div>

        <p v-if="issue" class="runner__reason" role="alert">{{ issue }}</p>
        <p v-if="verifying" role="status">正在核对操作范围…</p>
        <p v-if="!compact && !gate.allowed && gate.reason" class="runner__reason" role="status">
          {{ gate.reason }}
        </p>
        <p v-else-if="gate.allowed && gate.hint" class="runner__hint" role="status">{{ gate.hint }}</p>

        <details v-if="compact" class="runner__technical">
          <summary>接口详情</summary>
          <CapabilityHeader :cap="cap" />
        </details>
        <div v-if="showCurl" class="runner__curl">
          <div class="runner__curl-bar">
            <span>curl 预览（凭证以占位符呈现，不含明文）</span>
            <CopyButton :text="curlText" compact />
          </div>
          <pre class="runner__curl-code">{{ curlText }}</pre>
        </div>
      </section>

      <!-- 响应区 -->
      <section ref="resEl" tabindex="-1" class="runner__pane runner__res" aria-label="响应">
        <h2 class="runner__h">响应</h2>
        <div class="runner__res-body">
          <SseConsole
            v-if="run.isSse.value && run.streamShape.value === 'token'"
            :tokens="run.sse.tokens"
            :events="run.sse.events"
            :status="run.sse.status"
            :note="run.sse.note"
            :error="run.errorMessage.value"
            :elapsed-ms="run.elapsedMs.value"
            :trace-id="run.traceId.value"
          />
          <SseStageConsole
            v-else-if="run.isSse.value && run.isReflexion.value"
            :events="run.sse.events"
            :status="run.sse.status"
            :note="run.sse.note"
            :error="run.errorMessage.value"
            :elapsed-ms="run.elapsedMs.value"
            :trace-id="run.traceId.value"
          />
          <SseEventTimeline
            v-else-if="run.isSse.value"
            :events="run.sse.events"
            :status="run.sse.status"
            :note="run.sse.note"
            :error="run.errorMessage.value"
            :elapsed-ms="run.elapsedMs.value"
            :trace-id="run.traceId.value"
          />
          <ResponseViewer
            v-else
            :phase="run.phase.value"
            :data="run.result.value?.data"
            :text="run.result.value?.text"
            :http-status="run.httpStatus.value"
            :trace-id="run.traceId.value"
            :elapsed-ms="run.elapsedMs.value"
            :error="run.errorMessage.value"
          />
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.runner__technical { color: var(--text-muted); }
.runner__technical summary { cursor: pointer; font-size: var(--fs-sm); }
.runner {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  min-height: 0;
  /* 关键：在 flex 列父容器（.mon/.mm/.ch/.ie 等）里，带 auto 横向 margin 的子项若无确定宽度，
     会收缩到内容 max-content 宽度，导致运行器宽度随内容浮动、页页不一。显式 width:100% 让它
     撑满父容器（由 page/page--wide 的 max-width 封顶），宽度不再受内容影响。 */
  width: 100%;
}
.runner__grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-4);
  align-items: start;
}
.runner__pane {
  background: var(--glass-bg-strong);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(1.4);
  backdrop-filter: blur(var(--glass-blur)) saturate(1.4);
  border: 1px solid var(--glass-border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-glass);
  min-width: 0;
}
.runner__req {
  padding: var(--space-4);
}
.runner__h {
  font-size: var(--fs-xs);
  text-transform: uppercase;
  letter-spacing: 0.08em;
  color: var(--text-subtle);
  margin-bottom: var(--space-3);
}
.refund-hint {
  margin-top: var(--space-3);
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
.refund-receipt {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  justify-items: start;
  gap: var(--space-2);
  padding: var(--space-3);
  margin-block: var(--space-3);
  border: 1px solid var(--primary-border);
  border-radius: var(--radius);
  background: var(--primary-soft);
  overflow-wrap: anywhere;
}
.refund-receipt--pending {
  border-color: var(--warning-border);
  background: var(--warning-soft);
}
.refund-receipt p {
  margin: 0;
  font-size: var(--fs-sm);
}
.refund-receipt code {
  font-family: var(--font-mono);
  white-space: normal;
}
.refund-receipt [role='alert'] {
  color: var(--danger);
}
.refund-receipt a {
  color: var(--primary);
  font-weight: 600;
}
.refund-receipt__actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
.runner__actions {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
  margin-top: var(--space-2);
}
.runner__confirm {
  display: inline-flex;
  align-items: center;
  gap: var(--unit-6);
  font-size: var(--fs-sm);
  color: var(--danger);
}
.runner__presets {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2);
  margin-top: var(--space-2);
}
.runner__presets-label {
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
.btn--chip {
  padding: var(--space-1) var(--unit-10);
  font-size: var(--fs-sm);
  border-radius: var(--radius-pill);
}
.runner__reason {
  margin-top: var(--space-2);
  font-size: var(--fs-sm);
  color: var(--warning);
}
.runner__hint {
  margin-top: var(--space-2);
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
.runner__curl {
  margin-top: var(--space-3);
  border: 1px solid var(--code-border);
  border-radius: var(--radius);
  overflow: hidden;
}
.runner__curl-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  padding: var(--unit-6) var(--unit-10);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
  background: var(--surface-2);
}
.runner__curl-code {
  margin: 0;
  padding: var(--space-3);
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
  color: var(--text);
  background: var(--code-bg);
  overflow-x: auto;
}
.runner__res {
  display: flex;
  flex-direction: column;
  padding: var(--space-4) var(--space-4) 0;
}
.runner__res-body {
  flex: 1;
  min-height: var(--result-min);
  border: 1px solid var(--code-border);
  border-radius: var(--radius);
  margin-bottom: var(--space-4);
  overflow: hidden;
  display: flex;
  flex-direction: column;
  background: var(--code-bg);
}

/* 桌面：响应面随请求区滚动而吸顶（内部视图各自滚动）；≤1023 取消吸顶、维持堆叠。 */
@media (min-width: 1024px) {
  .runner__res {
    position: sticky;
    top: var(--space-4);
    max-height: calc(100dvh - var(--header-h) - var(--space-6));
  }
}
@media (max-width: 1023px) {
  .runner__grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
/* 手机档：执行主按钮独占一行易点，响应区最小高度收窄少占首屏 */
@media (max-width: 640px) {
  .runner__actions .btn--primary,
  .runner__actions .btn--stream,
  .runner__actions .btn--danger {
    flex: 1 1 100%;
  }
  .runner__res-body {
    min-height: var(--empty-min);
  }
}
</style>
