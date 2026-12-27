<script setup lang="ts">
import { provideModuleDirectory } from '../_shared/moduleDirectory'
import { beijingTime } from '../../utils/beijingTime'
/**
 * Async Monitor —— 通用任务中心工作台（module=tasks）。
 *
 * 顶部统一 ModuleHeader。常驻「会话任务时间线」贯穿深链 / 着陆两态（观测范式）：
 *   创建 / 查询任务后自动追踪；SSE 订阅实时状态（状态节点着色 + 重连 / 续订检查点指示）；含状态过滤。
 * 着陆分区：① 任务能力网格（创建 / lease / 更新 / 取消 / 流，排除死信）；
 *   ② webhook 死信 —— 从一张卡提升为常驻可观测区块（live 拉取，探测数组→ResultTable，兜底 ResponseViewer）。
 *
 * 深链沿用通用 CapabilityRunner，结果回流时间线。执行统一经 executionGate + runCapability / streamCapability。
 */
import { computed, onUnmounted, ref } from 'vue'
import { useDeleteConfirmation } from '../../composables/useDeleteConfirmation'
import { useAbortable } from '../../composables/useAbortable'
import { useCatalogStore } from '../../stores/catalog'
import { useSessionStore } from '../../stores/session'
import { runCapability } from '../../api/client'
import { streamCapability } from '../../api/sse'
import { humanizeError, isAbortError } from '../../api/errors'
import { executionGate } from '../../utils/gate'
import { tryParseJson } from '../../utils/json'
import type { Capability } from '../../types/catalog'
import type { FormValues } from '../../utils/validation'
import type { TrackedTask } from './types'
import CapabilityRunner from '../../components/capability/CapabilityRunner.vue'
import CapabilityCard from '../../components/capability/CapabilityCard.vue'
import ResponseViewer from '../../components/capability/ResponseViewer.vue'
import EmptyState from '../../components/common/EmptyState.vue'
import ModuleHeader from '../../components/layout/ModuleHeader.vue'
import WorkbenchSection from '../_shared/WorkbenchSection.vue'
import InfoNote from '../_shared/InfoNote.vue'
import ResultTable from '../_shared/ResultTable.vue'
import AsyncTaskTimeline from './AsyncTaskTimeline.vue'

const props = defineProps<{ moduleId: string; capId?: string; taskId?: string }>()
const catalog = useCatalogStore()
const session = useSessionStore()

const module = computed(() => catalog.moduleById('tasks'))
const cap = computed(() =>
  props.capId ? (module.value?.capabilities ?? []).find((c) => c.id === props.capId) : undefined,
)

// 任务能力网格（排除死信 —— 已提升为独立常驻区块）。
const deadletterCap = computed(() => catalog.capabilityById('async.deadletter'))
const gridCaps = computed(() =>
  (module.value?.capabilities ?? []).filter((c) => c.id !== 'async.deadletter'),
)

const tasks = ref<TrackedTask[]>([])
const streamHandles = new Map<string, { abort: () => void }>()
// 每任务订阅代号（issue-05）：重订阅后旧订阅的回调凭代号失效，不得改写新订阅状态。
const streamGens = new Map<string, number>()
// 每任务刷新序号（issue-16）：连点刷新时旧响应晚到不得覆盖新状态。
const refreshSeqs = new Map<string, number>()
/** 单任务事件缓存上限（issue-06）：与 useCapabilityRun 的 MAX_EVENTS 对齐，超出计入 dropped。 */
const MAX_TASK_EVENTS = 2000

function nowStr(): string {
  return beijingTime(Date.now())
}

function upsert(id: string, patch: Partial<TrackedTask>): TrackedTask {
  let t = tasks.value.find((x) => x.taskId === id)
  if (!t) {
    t = { taskId: id, status: 'PENDING', updatedAt: nowStr(), events: [] }
    tasks.value.unshift(t)
  }
  if (patch.status) t.status = patch.status
  if (patch.kind) t.kind = patch.kind
  if (patch.error !== undefined) t.error = patch.error
  if (patch.streaming !== undefined) t.streaming = patch.streaming
  t.updatedAt = nowStr()
  return t
}

function ingest(data: unknown): void {
  const record = (d: unknown): void => {
    if (d && typeof d === 'object') {
      const o = d as Record<string, unknown>
      if (typeof o.taskId === 'string') {
        upsert(o.taskId, {
          status: typeof o.status === 'string' ? o.status : undefined,
          kind: typeof o.kind === 'string' ? o.kind : undefined,
        })
      }
    }
  }
  if (Array.isArray(data)) data.forEach(record)
  else record(data)
}

function onRunnerResult(payload: { cap: Capability; data: unknown; status: number | null }): void {
  ingest(payload.data)
}

function findCap(id: string): Capability | undefined {
  return catalog.capabilityById(id)
}

async function refreshTask(id: string): Promise<void> {
  const getCap = findCap('async.get')
  if (!getCap || !session.hasCredential) return
  const my = (refreshSeqs.get(id) ?? 0) + 1
  refreshSeqs.set(id, my)
  try {
    const res = await runCapability(getCap, { taskId: id }, session.runContext())
    if (refreshSeqs.get(id) !== my) return // 已被更新的刷新取代 → 丢弃旧结果
    ingest(res.data)
  } catch (e) {
    if (refreshSeqs.get(id) !== my) return
    upsert(id, { error: humanizeError(e, getCap) })
  }
}

const { confirmDelete, checking, issue } = useDeleteConfirmation()
const cancelling = ref(false)
async function cancelTask(id: string): Promise<void> {
  const cancelCap = findCap('async.cancel')
  if (!cancelCap || cancelling.value || !executionGate(cancelCap, session.permissionContext()).allowed) return
  if (!(await confirmDelete(cancelCap.id, { taskId: id }))) return
  if (!tasks.value.some(t => t.taskId === id && !['SUCCEEDED', 'FAILED', 'CANCELLED'].includes(t.status))) return
  cancelling.value = true
  try {
    const res = await runCapability(cancelCap, { taskId: id }, session.runContext())
    const data = res.data as { taskId?: string; cancelled?: boolean } | null
    if (data?.taskId !== id || data.cancelled !== true) throw new Error('取消结果待核对，请刷新任务。')
    refreshSeqs.set(id, (refreshSeqs.get(id) ?? 0) + 1)
    upsert(id, { status: 'CANCELLED', error: null })
  } catch (e) {
    upsert(id, { error: humanizeError(e, cancelCap) })
  } finally {
    cancelling.value = false
  }
}

function streamTask(id: string): void {
  const streamCap = findCap('async.stream')
  if (!streamCap || !session.hasCredential) return
  streamHandles.get(id)?.abort()
  const gen = (streamGens.get(id) ?? 0) + 1
  streamGens.set(id, gen)
  const current = () => streamGens.get(id) === gen // 旧订阅回调失效（issue-05）
  const t = upsert(id, { streaming: true, error: null })
  // 记录订阅次数：第 2 次起视为重连（重新订阅）。lastEventId 即 Last-Event-ID 续订检查点。
  t.subscribes = (t.subscribes ?? 0) + 1
  const handle = streamCapability(
    streamCap,
    { taskId: id },
    session.runContext(),
    {
      onEvent: (ev) => {
        if (!current()) return
        // 有界缓存（issue-06）：超出上限只计 dropped，不再无限增长。
        if (t.events.length >= MAX_TASK_EVENTS) t.dropped = (t.dropped ?? 0) + 1
        else t.events.push(ev)
        if (ev.id) t.lastEventId = ev.id
        const parsed = tryParseJson(ev.data)
        if (parsed && typeof parsed === 'object' && 'status' in parsed) {
          const s = (parsed as Record<string, unknown>).status
          if (typeof s === 'string') upsert(id, { status: s })
        }
      },
      onNamed: (name, data) => {
        if (!current()) return
        if (name === 'error') upsert(id, { error: data || '流式错误' })
      },
      onError: (e) => {
        if (!current()) return
        upsert(id, { error: humanizeError(e, streamCap) })
      },
      onDone: () => {
        if (!current()) return
        upsert(id, { streaming: false })
        streamHandles.delete(id) // 终态释放 handle
      },
    },
    // 手动重订阅带上检查点（issue-04）：服务端从断点续发，事件不重复。
    { lastEventId: t.lastEventId },
  )
  streamHandles.set(id, handle)
}

onUnmounted(() => {
  streamHandles.forEach((h) => h.abort())
  streamHandles.clear()
})

// ── webhook 死信：常驻可观测区块（live 拉取）──
function firstArray(data: unknown, keys: string[]): unknown[] | null {
  if (Array.isArray(data)) return data
  if (data && typeof data === 'object') {
    const o = data as Record<string, unknown>
    for (const k of keys) if (Array.isArray(o[k])) return o[k] as unknown[]
  }
  return null
}

const deadRows = ref<Record<string, unknown>[] | null>(null)
const deadRaw = ref<unknown>(null)
const deadBusy = ref(false)
const deadError = ref<string | null>(null)
const deadLoaded = ref(false)
const deadAbort = useAbortable()

function parseDeadRows(data: unknown): Record<string, unknown>[] | null {
  const arr = firstArray(data, ['dead', 'deadLetters', 'entries', 'items', 'data', 'results', 'records'])
  if (!arr) return null
  return arr.filter((x): x is Record<string, unknown> => !!x && typeof x === 'object')
}
const deadFallback = computed(() => deadRaw.value != null && deadRows.value === null)

async function loadDeadletter(): Promise<void> {
  const capDl = deadletterCap.value
  if (!capDl) return
  const gate = executionGate(capDl, { ...session.permissionContext(), confirmed: false })
  if (!gate.allowed) {
    deadError.value = gate.reason ?? '当前不可执行。'
    return
  }
  deadBusy.value = true
  deadError.value = null
  deadRaw.value = null
  deadRows.value = null
  try {
    const res = await runCapability(capDl, {} as FormValues, session.runContext(deadAbort.fresh().signal))
    deadRaw.value = res.data ?? null
    deadRows.value = parseDeadRows(res.data)
  } catch (e) {
    if (isAbortError(e)) return
    deadError.value = humanizeError(e, capDl)
  } finally {
    deadBusy.value = false
    deadLoaded.value = true
  }
}
const directory = provideModuleDirectory()
const timeline = ref<HTMLElement>()
directory.register('会话任务时间线', timeline)
directory.track(timeline, () => tasks.value.length)
</script>

<template>
  <EmptyState
    v-if="!module"
    variant="error"
    title="模块不存在"
    description="未找到 tasks 模块。"
  />

  <div v-else class="mon">
    <!-- 选中能力：通用运行器（结果回流到时间线） -->
    <template v-if="capId && cap">
      <InfoNote v-if="cap.state === 'display-only' && cap.unavailableReason">{{ cap.title }} · {{ cap.unavailableReason }}</InfoNote>
      <CapabilityRunner v-else :key="cap.id" :cap="cap" :task-id="taskId" @result="onRunnerResult" />
    </template>

    <EmptyState
      v-else-if="capId && !cap"
      variant="error"
      title="能力不存在"
      :description="`未找到能力「${capId}」。`"
    />

    <!-- 模块着陆：模块头 + 任务能力网格 + 死信区块 -->
    <div v-else class="mon__land">
      <ModuleHeader :module-id="moduleId" :task-title="module.title" />

      <WorkbenchSection
        title="任务能力"
        subtitle="创建 / lease / 状态更新 / 取消 / 实时流。执行结果自动汇入下方「会话任务时间线」。"
      >
        <div class="mon__grid">
          <CapabilityCard
            v-for="(c, i) in gridCaps"
            :key="c.id"
            :cap="c"
            :module-id="module.id"
            :style="{ '--i': i }"
          />
        </div>
      </WorkbenchSection>

      <WorkbenchSection
        v-if="deadletterCap"
        title="webhook 死信"
        :outcome="!deadBusy && (deadError || deadRaw || deadLoaded)"
        subtitle="webhook 重试彻底失败后进入死信队列。此区块用于排障可观测（只读，无副作用）。"
      >
        <template #actions>
          <button
            type="button"
            class="btn btn--primary btn--sm"
            :disabled="deadBusy || !session.hasCredential"
            @click="loadDeadletter"
          >
            {{ deadBusy ? '加载中…' : deadLoaded ? '刷新死信' : '加载死信' }}
          </button>
        </template>
        <template #notice>
          <InfoNote v-if="!session.hasCredential" tone="warning">
            请先登录 才能拉取死信队列。
          </InfoNote>
          <InfoNote v-if="deadError" tone="danger" role="alert">{{ deadError }}</InfoNote>
        </template>

        <ResultTable
          v-if="deadRows && deadRows.length"
          :rows="deadRows"
          caption="webhook 死信条目"
        />
        <EmptyState
          v-else-if="deadRows && !deadRows.length"
          variant="empty"
          icon="✅"
          title="死信队列为空"
          description="当前租户下没有进入死信的 webhook 投递。"
        />
        <!-- 兜底：无法解析为条目数组时展示原始响应，绝不臆造字段。 -->
        <div v-else-if="deadFallback" class="mon__fallback">
          <ResponseViewer phase="success" :data="deadRaw" />
        </div>
        <EmptyState
          v-else-if="!deadLoaded"
          variant="empty"
          icon="📮"
          title="尚未加载死信"
          description="点击右上「加载死信」拉取当前租户的 webhook 死信队列。"
        />
      </WorkbenchSection>
    </div>

    <!-- 常驻任务时间线（深链 / 着陆两态皆在） -->
    <section ref="timeline" tabindex="-1" class="mon__timeline" aria-label="任务时间线">
      <div class="mon__timeline-head">
        <h2 class="mon__timeline-title">会话任务时间线</h2>
        <button v-if="!capId" type="button" class="btn btn--ghost btn--sm" @click="directory.back">返回目录</button>
        <span class="mon__timeline-hint">
          创建 / 查询任务后自动追踪；SSE 订阅实时状态（重新订阅会记为重连，最近事件 id 即 Last-Event-ID 续订检查点）。
        </span>
      </div>
      <InfoNote v-if="issue" tone="danger" role="alert">{{ issue }}</InfoNote>
      <AsyncTaskTimeline
        :tasks="tasks"
        :disabled="!session.hasCredential || checking || cancelling"
        @stream="streamTask"
        @refresh="refreshTask"
        @cancel="cancelTask"
      />
    </section>
  </div>
</template>

<style scoped>
.mon {
  display: flex;
  flex-direction: column;
}
.mon__land {
  max-width: var(--content-max);
  margin: 0 auto;
  width: 100%;
  padding: var(--space-6) var(--space-5) var(--space-3);
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}
.mon__grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(var(--card-min), 1fr));
  gap: var(--space-4);
}
.mon__fallback {
  min-height: var(--empty-min);
  border: 1px solid var(--code-border);
  border-radius: var(--radius);
  background: var(--code-bg);
  overflow: hidden;
}
.mon__timeline {
  max-width: var(--content-max);
  margin: 0 auto;
  width: 100%;
  padding: var(--space-3) var(--space-5) var(--space-6);
}
.mon__timeline-head {
  display: flex;
  align-items: baseline;
  gap: var(--space-3);
  flex-wrap: wrap;
  margin-bottom: var(--space-3);
}
.mon__timeline-title {
  font-size: var(--fs-lg);
  font-weight: 700;
}
.mon__timeline-hint {
  font-size: var(--fs-sm);
  color: var(--text-subtle);
}
</style>
