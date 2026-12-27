<script setup lang="ts">
import { computed, inject, nextTick, ref, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, routeLocationKey } from 'vue-router'
import type { Capability } from '../../types/catalog'
import type { FormValues } from '../../utils/validation'
import type { GateResult } from '../../utils/gate'
import type { useCapabilityRun } from '../../composables/useCapabilityRun'
import PageHeading from '../_shared/PageHeading.vue'
import CopyButton from '../../components/common/CopyButton.vue'
import { useConfirmation, usePendingChanges } from '../work/confirmation'
import { useWorkspacePermissions } from '../work/permissions'
import { executionShortcut } from '../../utils/executionShortcut'
import { recordLink, validFlowId } from '../work/flowHistory'
import { flowReceipt, useRefundStore, type RefundReceipt } from './refund'

const props = defineProps<{
  cap: Capability
  gate: GateResult
  run: ReturnType<typeof useCapabilityRun>
  verified?: RefundReceipt | null
  settledRefundId?: string
  checking: boolean
  receiptNote: string
}>()
const values = defineModel<FormValues>({ required: true })
const emit = defineEmits<{ submit: []; check: []; release: []; reset: [] }>()
const route = inject(routeLocationKey, null)
const refund = useRefundStore()
const ask = useConfirmation()
const { can } = useWorkspacePermissions()
const start = computed(() => props.cap.id === 'workflow.refund.start')
const pending = computed(() => start.value && !!refund.pending)
const confirming = ref(false)
const busy = computed(() => props.run.running.value || props.checking || confirming.value)
const field = ref<HTMLInputElement | HTMLTextAreaElement>()
const resultBox = ref<HTMLElement>()
const problem = ref('')
const message = computed(() => String(values.value.message ?? '').trim())
const instance = computed(() => String(values.value.instanceId ?? '').trim())
const result = computed(() => start.value ? props.verified :
  props.run.phase.value === 'success' ? flowReceipt(props.run.result.value?.data, instance.value) : undefined)
const settled = computed(() => !!result.value && (result.value.status === 'COMPLETED' ||
  result.value.instanceId === props.settledRefundId))
const failed = computed(() => {
  if (props.receiptNote && pending.value) return props.receiptNote
  if (props.run.phase.value === 'error') return props.run.errorMessage.value || '暂时无法获取结果，请重试。'
  if (!start.value && props.run.phase.value === 'success' && !result.value) return '返回的流程编号或状态不匹配，请重新查询。'
  return ''
})
const dirty = computed(() => start.value && !result.value && !pending.value &&
  Object.values(values.value).some(v => String(v ?? '').trim()))
usePendingChanges(() => dirty.value || pending.value)
function leave() {
  if (busy.value) return ask('申请或查询尚未完成。离开后请先核对流程记录，避免重复操作。确认离开？')
  return !dirty.value || ask('退款申请尚未提交。确认放弃本页修改？')
}
onBeforeRouteLeave(leave)
onBeforeRouteUpdate((to, from) => to.path === from.path ? true : leave())

watch(() => route?.query.id, id => {
  if (start.value) return
  props.run.reset()
  values.value = { instanceId: typeof id === 'string' ? id : '' }
}, { immediate: true })
watch([result, failed, pending, busy], async () => {
  if (busy.value || (!result.value && !failed.value && !pending.value)) return
  await nextTick()
  resultBox.value?.focus()
})

function input(name: string, event: Event) {
  if (busy.value || pending.value || (start.value && result.value)) return
  problem.value = ''
  if (props.run.phase.value !== 'idle') props.run.reset()
  values.value = { ...values.value, [name]: (event.target as HTMLInputElement).value }
}
function handleShortcut(event: KeyboardEvent) {
  if (executionShortcut(event, busy.value) === 'run') field.value?.form?.requestSubmit()
}
async function submit() {
  if (busy.value || !props.gate.allowed || pending.value || (start.value && result.value)) return
  const text = start.value ? message.value : instance.value
  if (!text || (!start.value && !validFlowId(text))) {
    problem.value = start.value ? '请填写退款对象和申请说明。' : '请填写有效的流程编号，可从流程记录复制。'
    field.value?.focus()
    return
  }
  if (start.value) {
    const original = values.value
    confirming.value = true
    const ok = await ask('请核对本次退款申请。提交后可在流程记录中查看进度。\n\n' + text)
    confirming.value = false
    if (!ok || original !== values.value || !props.gate.allowed || pending.value) return
  }
  values.value = { ...values.value, [start.value ? 'message' : 'instanceId']: text }
  await nextTick()
  emit('submit')
}
async function reset() {
  emit('reset')
  await nextTick()
  field.value?.focus()
}
</script>

<template>
  <div class="work workflow-task">
    <PageHeading icon="workflow" :title="start ? '发起退款' : '流程查询'"
      :hint="start ? '提交申请后，可在流程记录查看进度和处理意见。' : '输入提交申请时收到的流程编号。'">
      <RouterLink to="/work/history">流程记录</RouterLink>
    </PageHeading>
    <div class="flow-columns">
      <form class="box stack" @submit.prevent="submit"
        @keydown="handleShortcut">
        <fieldset class="stack" :disabled="busy || pending || (start && !!result)">
          <template v-if="start">
            <label for="refund-message">退款对象与申请说明（必填）</label>
            <textarea id="refund-message" ref="field" class="form-control" rows="5"
              :value="String(values.message ?? '')" required placeholder="请填写订单号、商品、退款金额和原因"
              :aria-invalid="!!problem" :aria-describedby="problem ? 'flow-help flow-error' : 'flow-help'" @input="input('message', $event)" />
            <small id="flow-help">请勿填写银行卡号、密码或验证码。提交前可再次核对。</small>
            <details>
              <summary>可选参数</summary>
              <div class="stack options">
                <label>关联会话编号<input :value="values.chatId" @input="input('chatId', $event)" /></label>
                <label>防重复提交编号<input :value="values.dedupeId" maxlength="128" pattern="[A-Za-z0-9._:\-]{1,128}"
                  placeholder="留空自动生成" @input="input('dedupeId', $event)" /></label>
                <label>处理结果回调地址<input type="url" :value="values.webhookUrl" @input="input('webhookUrl', $event)" /></label>
              </div>
            </details>
          </template>
          <template v-else>
            <label for="flow-id">流程编号（必填）</label>
            <input id="flow-id" ref="field" class="form-control" required maxlength="128"
              :value="values.instanceId" :aria-invalid="!!problem" :aria-describedby="problem ? 'flow-error' : undefined" @input="input('instanceId', $event)" />
          </template>
          <p v-if="problem" id="flow-error" role="alert">{{ problem }}</p>
          <p v-if="!gate.allowed" role="status">{{ gate.reason }}</p>
          <button v-if="!start || (!pending && !result)" class="btn btn--primary" :disabled="!gate.allowed">
            {{ busy ? '处理中…' : start ? '核对并提交申请' : '查询流程' }}
          </button>
        </fieldset>
        <button v-if="busy && run.running.value" type="button" class="btn btn--ghost" @click="run.abort()">
          {{ start ? '停止等待，稍后核对' : '取消查询' }}
        </button>
        <button v-if="start && result" type="button" class="btn btn--ghost" @click="reset">发起另一笔申请</button>
      </form>

      <section ref="resultBox" class="box stack" tabindex="-1" aria-live="polite" aria-label="办理进度">
        <h2>{{ start ? '申请进度' : '查询结果' }}</h2>
        <p v-if="failed" role="alert">{{ failed }}</p>
        <p v-if="busy" role="status">{{ checking ? '正在核对原申请…' : '正在处理…' }}</p>
        <template v-else-if="pending">
          <strong>申请结果待确认，请先核对原申请。</strong>
          <p>防重复提交编号 {{ refund.pending?.dedupeId }}</p>
          <small>只查询原申请。刷新页面后请在流程记录核实，避免重复发起。</small>
          <button class="btn btn--primary" :disabled="!gate.allowed" @click="emit('check')">核对原申请回执</button>
          <button class="link" @click="emit('release')">已人工核实，结束核对</button>
        </template>
        <template v-else-if="result">
          <strong>{{ settled ? '流程已办结' : result.status ? '等待审批' : '已确认原申请，请在流程记录查看进度' }}</strong>
          <p v-if="result.deduplicated">已找到原申请，本次未重复发起。</p>
          <div class="row">
            <span>流程编号 {{ result.instanceId }}</span>
            <CopyButton :text="result.instanceId" label="复制编号" compact />
          </div>
          <p v-if="result.reply">{{ result.reply }}</p>
          <RouterLink :to="recordLink(result.instanceId)">查看流程记录 →</RouterLink>
          <RouterLink v-if="start" :to="{ path: '/m/workflow/workflow.instances.get', query: { id: result.instanceId } }">
            跟踪此流程 →
          </RouterLink>
          <RouterLink v-if="!settled && result.taskId && can('approve')"
            :to="{ path: '/work/approvals', query: { id: result.taskId } }">有审批权限时查看待办 →</RouterLink>
        </template>
        <p v-else-if="!failed" class="muted">
          {{ start ? '提交后显示流程编号和当前状态。需要人工审批时，审批人可在待办中处理。' : '尚未查询。忘记编号时，可打开流程记录查找。' }}
        </p>
      </section>
    </div>
    <details class="box flow-tech">
      <summary>开发者详情</summary>
      <RouterLink :to="{ query: { ...route?.query, view: 'developer' } }">打开通用运行器 →</RouterLink>
      <slot name="technical" />
    </details>
  </div>
</template>

<style scoped>
.flow-columns {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, var(--form-max)), 1fr));
  align-items: start;
  gap: var(--space-4);
}
.flow-columns > *, fieldset { min-width: 0; }
fieldset { padding: 0; margin: 0; border: 0; }
summary { cursor: pointer; }
.flow-tech, .options { margin-top: var(--space-4); }
.options label { display: grid; gap: var(--space-2); }
.flow-tech > a { display: inline-block; margin-block: var(--space-3); }
[role="alert"] { color: var(--danger); }
</style>
