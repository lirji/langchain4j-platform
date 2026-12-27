<script setup lang="ts">
import { vOptionList } from '../_shared/optionList'
import { provideModuleDirectory } from '../_shared/moduleDirectory'
import { useBreakpoint } from '../../composables/useBreakpoint'
import TaskCard from '../_shared/TaskCard.vue'
import { useTaskFocus } from '../_shared/taskFocus'
const { isPhone } = useBreakpoint()
import { beijingTime } from '../../utils/beijingTime'
import PageHeading from "../_shared/PageHeading.vue"
import Drawer from '../work/Drawer.vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, routeLocationKey } from 'vue-router'
import {usePendingChanges,useConfirmation} from '../work/confirmation'
const ask=useConfirmation()
import { usePageSize } from '../work/preferences'
const listSize=usePageSize()
import {usePagination} from '../_shared/pagination'
import PageNav from '../_shared/PageNav.vue'
import { listFlows } from '../work/flowHistory'
import ApprovalFeedback from './ApprovalFeedback.vue'
import { useRead } from '../work/read'
import { refundReceipt } from './refund'
import { validInbox, type Approval as InboxTask } from '../work/approvalInbox'
import { useNoticeUpdates } from '../work/feed'
import { computed, inject, watch, nextTick, onMounted, onScopeDispose, reactive, ref } from 'vue'
import { useAbortable } from '../../composables/useAbortable'
import { useCatalogStore } from '../../stores/catalog'
import { useSessionStore } from '../../stores/session'
import { runCapability } from '../../api/client'
import { ApiError, humanizeError, isAbortError } from '../../api/errors'
import { executionGate } from '../../utils/gate'
import type { Capability } from '../../types/catalog'
import type { FormValues } from '../../utils/validation'
import CapabilityRunner from '../../components/capability/CapabilityRunner.vue'
import EmptyState from '../../components/common/EmptyState.vue'
import ModuleHeader from '../../components/layout/ModuleHeader.vue'
import WorkbenchSection from '../_shared/WorkbenchSection.vue'
import InfoNote from '../_shared/InfoNote.vue'

const props = defineProps<{ moduleId: string; capId?: string; inboxOnly?: boolean; initialId?: string }>()
const catalog = useCatalogStore()
const session = useSessionStore()
const notices = useNoticeUpdates()
const completed = reactive(new Set<string>())
// 服务端的任务和流程一一绑定。清单暂时消失或加载失败时，仍要保护原流程的意见与办结记录。
// 旧接口从未提供流程编号时按原任务显示，已见过的绑定不能因字段消失而降级。
const taskFlows = new Map<string, string | undefined>()
function sameFlow(taskId: string, instanceId?: string) {
  return !taskFlows.has(taskId) || taskFlows.get(taskId) === instanceId
}
const inconsistentTask = '待办数据异常，请核对任务编号、流程编号和认领人后刷新。'
// 办结后仅核对本人发起的流程。复核人不能从他人的回执推断自己收到了一条新通知。
const results = useRead(listFlows, false)
watch(results.data, value => { if (value) notices?.flows(value) })

const module = computed(() => catalog.moduleById(props.moduleId))
const focusedCap = computed(() =>
  props.capId ? (module.value?.capabilities ?? []).find((c) => c.id === props.capId) : undefined,
)

// 各分区能力（catalog 为事实源；缺失则优雅跳过对应区块）。
const route = inject(routeLocationKey, null)
const workflowTask = computed(() => route?.query.view !== 'developer' &&
  (props.capId === 'workflow.refund.start' || props.capId === 'workflow.instances.get'))
const initialFlowId = computed(() => typeof route?.query.id === 'string' ? route.query.id : '')
const startCap = computed(() => catalog.capabilityById('workflow.refund.start'))
const tasksListCap = computed(() => catalog.capabilityById('workflow.tasks.list'))
const claimCap = computed(() => catalog.capabilityById('workflow.tasks.claim'))
const unclaimCap = computed(() => catalog.capabilityById('workflow.tasks.unclaim'))
const completeCap = computed(() => catalog.capabilityById('workflow.tasks.complete'))
const instancesGetCap = computed(() => catalog.capabilityById('workflow.instances.get'))
const purgeCap = computed(() => catalog.capabilityById('workflow.data.purge'))

// ── 本会话串联状态（不落库，刷新即清空）──
interface StartedItem {
  instanceId?: string
  taskId?: string
  status?: string
  reply?: string
  deduplicated: boolean
  at: string
}
const previewId = ref('')
const preview = computed(() => taskPage.value.find(t => t.taskId === previewId.value))
const startedItems = ref<StartedItem[]>([])
const settledRefundId = computed(() => {
  const latest = startedItems.value[0]
  return latest?.taskId && completed.has(latest.taskId) ? latest.instanceId : undefined
})
const inboxTasks = ref<InboxTask[]>([])
const inboxLoaded = ref(false)
const selectedTaskId = ref<string | null>(props.initialId || null)
const search = ref('')
const unclaimed = ref(false)
const draftOnly = ref(false)
const comments = reactive<Record<string, string>>(Object.create(null))
const drafts = computed(() => Object.keys(comments).filter(id => comments[id]?.trim()))
const pendingDrafts = computed(() => inboxTasks.value.filter(t => comments[t.taskId]?.trim()).length)
// 待办可能已由同事处理。意见只保留在当前页面，不随列表刷新丢失，也不允许从此处重新提交。
const detachedDrafts = computed(() => {
  const current = new Set(inboxTasks.value.map(t => t.taskId))
  return drafts.value.filter(id => !current.has(id))
})
const keepList = ref(false)
const resumePage = ref<number | null>(null)
const refreshButton = ref<HTMLButtonElement>()
const listPanel = ref<HTMLElement>()
const focusTask = useTaskFocus(listPanel, isPhone)

async function closePreview() {
  const id = previewId.value
  previewId.value = ''
  await nextTick()
  if (id && !previewId.value && !selectedTaskId.value) focusTask(id, 'summary')
}

async function backToInbox() {
  const previous = selectedTaskId.value
  keepList.value = true
  selectedTaskId.value = null
  // 已清空的草稿不再符合筛选，退出该筛选后重新定位到原任务。
  if (draftOnly.value && previous && !comments[previous]?.trim()) {
    draftOnly.value = false
    await nextTick()
    const index = visibleTasks.value.findIndex(t => t.taskId === previous)
    if (index >= 0) locate(index)
  }
  await nextTick()
  if (!previous || !focusTask(previous)) listPanel.value?.focus()
}
const detailPanel = ref<HTMLElement>()
const available = computed(() => inboxTasks.value.filter(t => !t.assignee).length)
const listGate = computed(() => tasksListCap.value && executionGate(tasksListCap.value, session.permissionContext()))
const denied = computed(() => props.inboxOnly && session.hasCredential && !listGate.value?.allowed)
watch(() => props.initialId, id => {
  if (!props.inboxOnly) return
  search.value = ''
  unclaimed.value = false
  draftOnly.value = false
  keepList.value = false
  resumePage.value = null
  previewId.value = ''
  selectedTaskId.value = id || null
  receiptId.value = ''
  actionNote.value = null
  assignmentWarning.value = ''
  if (canAct.value) void refreshInbox()
})
const visibleTasks = computed(() => inboxTasks.value.filter(t =>
  (!unclaimed.value || !t.assignee) &&
  (!draftOnly.value || comments[t.taskId]?.trim() || t.taskId === selectedTaskId.value) &&
  [t.taskId,t.name,t.summary,t.assignee,t.instanceId].some(v => v?.toLowerCase().includes(search.value.trim().toLowerCase()))))
const {items:taskPage,page,go,locate}=usePagination(()=>visibleTasks.value,listSize)
watch([search, unclaimed, draftOnly, listSize], () => {
  resumePage.value = null
  go(1)
})
function turnPage(n:number){
  go(n)
  selectedTaskId.value=null
}
const receiptId = ref('')
const missingTaskNote = '该任务已不在待办列表，请重新选择。'
const actionError = ref<string | null>(null)
const assignmentWarning = ref('')
const actionNote = ref<string | null>(null)
const busyKey = ref<string | null>(null)
const feedbackPanel = ref<InstanceType<typeof ApprovalFeedback>>()
const actionTask = ref('')
const uncertain = reactive(new Set<string>())
const inboxRequested = ref(false)
const inline = computed(() => props.inboxOnly && !!actionTask.value && selectedTask.value?.taskId === actionTask.value)
const feedback = computed(() => {
  const verify = !!selectedTask.value && uncertain.has(selectedTask.value.taskId)
  if (!assignmentWarning.value && !actionNote.value && !actionError.value && !verify) return null
  return {
    note: actionNote.value, info: actionNote.value === missingTaskNote, warning: assignmentWarning.value,
    error: actionError.value || (verify ? '这笔审批结果尚未确认，请先核对最新待办。' : null),
    receipt: props.inboxOnly ? receiptId.value : '',
    resume: !denied.value && session.hasCredential ? resumePage.value : null,
    verify, busy: !!busyKey.value,
  }
})
async function revealFeedback() {
  await nextTick()
  if (!disposed) feedbackPanel.value?.reveal()
}
async function verifyDecision() {
  const id = selectedTaskId.value
  if (!id || !uncertain.has(id) || !canAct.value) return
  await refreshInbox()
  await nextTick()
  if (disposed || (document.activeElement !== document.body && document.activeElement !== detailPanel.value)) return
  if (selectedTask.value?.taskId === id && inboxLoaded.value) {
    detailPanel.value?.querySelector('textarea')?.focus()
  } else if (feedbackPanel.value) {
    feedbackPanel.value.reveal()
  } else {
    refreshButton.value?.focus()
  }
}
function canHandle(taskId: string) {
  return canAct.value && !completed.has(taskId) && !uncertain.has(taskId)
}
function stillListed(item: StartedItem) {
  return !!item.taskId && sameFlow(item.taskId, item.instanceId) && (!inboxRequested.value || (inboxLoaded.value &&
    inboxTasks.value.some(task => task.taskId === item.taskId && task.instanceId === item.instanceId)))
}
const processing = computed(() => !!busyKey.value && busyKey.value !== 'list')
usePendingChanges(() => !!drafts.value.length || processing.value)
function confirmLeaving() {
  const count = drafts.value.length
  if (processing.value) {
    const warning = count ? '本页的 ' + count + ' 条审批意见不会保留。' : ''
    return ask('审批操作正在处理，离开后请求仍可能生效。' + warning + '确认离开？', '仍然离开')
  }
  return !count || ask('还有 ' + count + ' 条审批意见未提交，离开后将丢失。确认离开？', '放弃意见并离开')
}
onBeforeRouteLeave(confirmLeaving)
// /m/:moduleId 共用同一路由记录。切换业务模块会卸载审批工作台，仅改变查询条件则保留意见。
onBeforeRouteUpdate((to, from) => to.params.moduleId === from.params.moduleId || confirmLeaving())
function clearFilters() {
  search.value = ''
  unclaimed.value = false
  draftOnly.value = false
}
async function clearDraft(id: string, event: MouseEvent) {
  if (await ask('清除任务 ' + id + ' 的未提交意见？', '清除意见', { trigger: event.currentTarget })) delete comments[id]
}

const selectedTask = computed<InboxTask | null>(
  () => taskPage.value.find((t) => t.taskId === selectedTaskId.value) ?? null,
)

function asStr(v: unknown): string | undefined {
  if (v == null) return undefined
  if (typeof v === 'string') return v.trim() ? v : undefined
  if (typeof v === 'number' || typeof v === 'boolean') return String(v)
  return undefined
}

/** 统一优先级徽章：P0=danger / P1=warning / P2=neutral（取字符串中的数字位；无则 neutral）。 */
function prioDigit(p?: string): number | null {
  if (!p) return null
  const m = /\d/.exec(p)
  return m ? Number(m[0]) : null
}
function prioLabel(p?: string): string {
  const d = prioDigit(p)
  return d == null ? String(p) : `P${d}`
}
function prioTone(p?: string): 'danger' | 'warning' | 'neutral' {
  const d = prioDigit(p)
  if (d === 0) return 'danger'
  if (d === 1) return 'warning'
  return 'neutral'
}

const actionAbort = useAbortable()

/**
 * 复用 executionGate + runCapability 驱动一次动作（不手写 fetch，不绕过安全闸门）。
 * clearMessages=false 供动作后的静默刷新使用：刷新成功不得清掉动作自身的错误/成功提示（issue-01）。
 */
async function exec(
  cap: Capability | undefined,
  values: FormValues,
  key: string,
  opts: { clearMessages?: boolean } = {},
): Promise<unknown> {
  if (disposed || !cap) return undefined
  const gate = executionGate(cap, { ...session.permissionContext(), confirmed: false })
  if (!gate.allowed) {
    actionError.value = gate.reason ?? '当前不可执行。'
    return undefined
  }
  busyKey.value = key
  if (opts.clearMessages !== false) {
    actionError.value = null
    assignmentWarning.value = ''
    actionTask.value = typeof values.taskId === 'string' ? values.taskId : ''
    // 刷新列表只读，不应抹掉已经确认的办理结果及其历史入口。
    if (key !== 'list' || !receiptId.value) {
      actionNote.value = null
      receiptId.value = ''
    }
  }
  const controller = actionAbort.fresh()
  try {
    const res = await runCapability(cap, values, session.runContext(controller.signal))
    return controller.signal.aborted ? undefined : res.data
  } catch (e) {
    if (isAbortError(e) || controller.signal.aborted) return undefined
    let failure = humanizeError(e, cap)
    if (key.startsWith('complete:') && (!(e instanceof ApiError) || e.status >= 500)) {
      uncertain.add(String(values.taskId))
    }
    if (props.inboxOnly && key !== 'list') {
      if (e instanceof ApiError && e.status === 409) {
        failure = '任务 ' + values.taskId + ' 状态已变化（409），请核对最新认领人和办理状态。'
      } else if (e instanceof ApiError && e.status === 404) {
        failure = '任务 ' + values.taskId + ' 已不在可处理范围内（404）。请核对待办或流程记录。'
      } else if (key.startsWith('complete:') && (!(e instanceof ApiError) || e.status >= 500)) {
        failure = '无法确认任务 ' + values.taskId + ' 的审批结果，请先核对流程记录，避免重复提交。'
      }
    }
    actionError.value = opts.clearMessages === false
      ? [actionError.value, receiptId.value ? '待办刷新失败，请点击「刷新待办」，无需重复审批。' : '待办刷新失败，请点击「刷新待办」核对。', failure].filter(Boolean).join(' ')
      : failure
    return undefined
  } finally {
    if (!controller.signal.aborted) busyKey.value = null
  }
}

/** CapabilityRunner 成功回调：把 StartResult 记入本地列表，便于后续认领/审批。 */
function onRunnerResult(payload: { cap: Capability; data: unknown; status: number | null }): void {
  if (disposed) return
  if (payload.cap.id === 'workflow.tasks.list' && validInbox(payload.data)) {
    const tasks = parseInbox(payload.data)
    if (tasks.every(t => sameFlow(t.taskId, t.instanceId))) {
      notices?.approvals(tasks.filter(t => !completed.has(t.taskId)))
    }
    return
  }
  if (payload.cap.id === 'workflow.tasks.complete' && notices) {
    if (canAct.value) void loadInbox(false)
    void results.load()
    return
  }
  if (payload.cap.id !== 'workflow.refund.start') return
  const row = refundReceipt(payload.data, true)
  if (!row) return
  const taskId = row.taskId ?? undefined
  if (taskId) {
    if (!sameFlow(taskId, row.instanceId)) {
      actionError.value = inconsistentTask
      return
    }
    taskFlows.set(taskId, row.instanceId)
  }
  // 同一幂等请求再次命中，只展示该实例的一份操作入口。
  startedItems.value = startedItems.value.filter(item => item.instanceId !== row.instanceId)
  startedItems.value.unshift({
    instanceId: row.instanceId,
    taskId,
    status: taskId ? '待审批' : row.status === 'COMPLETED' ? '已办结' : '已受理',
    reply: asStr(row.reply),
    deduplicated: row.deduplicated === true,
    at: beijingTime(Date.now()),
  })
  if (!notices) return
  if (taskId && canAct.value) void loadInbox(false)
  if (row.status === 'COMPLETED') void results.load()
}

function parseInbox(data: unknown): InboxTask[] {
  const arr = Array.isArray(data) ? data : []
  return arr
    .filter((x): x is Record<string, unknown> => !!x && typeof x === 'object')
    .map((o) => ({
      taskId: asStr(o.taskId) ?? '',
      name: asStr(o.name),
      instanceId: asStr(o.instanceId),
      priority: asStr(o.priority),
      summary: asStr(o.summary),
      assignee: asStr(o.assignee),
    }))
    .filter((t) => t.taskId)
}

let disposed = false
onScopeDispose(() => { disposed = true })

/** 拉取待办。clearMessages=false（动作后的静默刷新）不清除也不覆盖动作消息。 */
async function loadInbox(clearMessages: boolean): Promise<void> {
  inboxRequested.value = true
  const data = await exec(tasksListCap.value, {}, 'list', { clearMessages })
  if (disposed) return
  const valid = validInbox(data)
  // 开发者视图兼容旧清单中的空占位。重复编号和错误认领人仍阻止操作。
  const legacy = !props.inboxOnly && Array.isArray(data) && validInbox(data.filter(row => row?.taskId))
  const tasks = valid || legacy ? parseInbox(data) : null
  if (!tasks || tasks.some(t => !sameFlow(t.taskId, t.instanceId))) {
    // 失败时撤下旧操作，分页器会随空数组回到首页。连续失败保留首次中断的位置。
    if (inboxLoaded.value) resumePage.value = page.value
    previewId.value = ''
    inboxTasks.value = []
    inboxLoaded.value = false
    if (!actionError.value) actionError.value = Array.isArray(data)
      ? inconsistentTask
      : '待办格式异常，请刷新重试。'
    return
  }
  if (data !== undefined) {
    // 整批校验通过才写入绑定，避免异常清单污染后续正常重读。
    for (const task of tasks) taskFlows.set(task.taskId, task.instanceId)
    // 动作后的自动刷新不解除未知结果的保护。用户主动核对后，仅重新开放确实仍在队列中的任务。
    if (clearMessages && valid) {
      for (const task of tasks) uncertain.delete(task.taskId)
    }
    // 已核实终态的任务不能被滞后的列表重新放回可操作区。
    inboxTasks.value = tasks.filter(task => !completed.has(task.taskId))
    if (valid) notices?.approvals(inboxTasks.value)
    if (tasks.length !== inboxTasks.value.length && !actionError.value) {
      actionError.value = '已办结任务仍在待办列表中，已暂停重复办理。请核对流程记录后刷新。'
    }
    inboxLoaded.value = true
    // 深链过期后即使再次刷新，也不替用户选中另一笔审批。
    if (props.inboxOnly && !keepList.value && !selectedTaskId.value && props.initialId && !receiptId.value) selectedTaskId.value = props.initialId
    if (!inboxTasks.value.some((t) => t.taskId === selectedTaskId.value)) {
      if (props.inboxOnly && selectedTaskId.value) {
        selectedTaskId.value = null
        if (clearMessages && !receiptId.value) actionNote.value = missingTaskNote
      } else selectedTaskId.value = props.inboxOnly && (keepList.value || inboxTasks.value.length !== 1) ? null : taskPage.value[0]?.taskId ?? null
    }
    const index=visibleTasks.value.findIndex(t=>t.taskId===selectedTaskId.value)
    if (index >= 0) locate(index)
    else if (resumePage.value !== null) go(resumePage.value)
    resumePage.value = null
    // 单条自动进入只适用于首次打开。看过列表后由用户选择下一笔。
    if (props.inboxOnly && !selectedTaskId.value && !props.initialId) keepList.value = true
    if (props.inboxOnly && props.initialId && selectedTaskId.value === props.initialId && clearMessages) {
      await nextTick()
      detailPanel.value?.focus()
    }
  }
}

function refreshInbox(): Promise<void> {
  return loadInbox(true)
}

async function refreshFromButton() {
  const hadFocus = document.activeElement === refreshButton.value
  await refreshInbox()
  await nextTick()
  if (hadFocus && document.activeElement === document.body) {
    refreshButton.value?.focus({ preventScroll: true })
  }
}

async function selectTask(taskId: string) {
  previewId.value = ''
  selectedTaskId.value = taskId
  if (props.inboxOnly) {
    await nextTick()
    detailPanel.value?.focus()
  }
}

// 认领回执只代表操作当时。再次读取期间，同事可能已经接手或办结。
async function refreshAssignment(taskId: string, expected: string | undefined) {
  const confirmed = props.inboxOnly && !actionError.value
  await loadInbox(false)
  if (!confirmed || disposed) return
  if (!inboxLoaded.value) {
    assignmentWarning.value = '任务 ' + taskId + (expected ? ' 的认领' : ' 的取消认领') + '已确认，当前分工仍需刷新核对。'
    return
  }
  const current = inboxTasks.value.find(t => t.taskId === taskId)
  if (!current) {
    assignmentWarning.value = '任务 ' + taskId + ' 已不在当前待办中，请核对流程记录。'
  } else if (current.assignee !== expected) {
    const state = current.assignee ? '当前由 ' + current.assignee + ' 认领' : '当前未认领'
    assignmentWarning.value = '任务 ' + taskId + ' 的分工已变化，' + state + '。请核对后再处理。'
  } else {
    actionNote.value = (expected ? '已认领任务 ' : '已取消认领任务 ') + taskId + '。'
  }
}

async function claim(taskId: string): Promise<void> {
  if (!canHandle(taskId)) return
  const receipt = await exec(claimCap.value, { taskId }, `claim:${taskId}`) as Partial<InboxTask> | null
  const owner = receipt?.assignee
  if (props.inboxOnly && !actionError.value) {
    if (receipt?.taskId === taskId && sameFlow(taskId, receipt.instanceId ?? undefined) &&
      typeof owner === 'string' && owner.trim()) {
      unclaimed.value = false
    } else {
      actionError.value = '无法确认任务 ' + taskId + ' 的认领结果，请核对最新认领人。'
    }
  }
  await refreshAssignment(taskId, owner)
  await revealFeedback()
}
async function unclaim(taskId: string, event: MouseEvent): Promise<void> {
  const current = selectedTask.value
  if (!canHandle(taskId) || current?.taskId !== taskId) return
  if (!await ask('确认取消任务 ' + taskId + ' 的认领？当前认领人 ' + selectedTask.value?.assignee, '取消认领', { back: '保留认领', trigger: event.currentTarget })) return
  if (disposed || !canHandle(taskId) || current !== selectedTask.value) return
  await exec(unclaimCap.value, { taskId }, `unclaim:${taskId}`)
  await refreshAssignment(taskId, undefined)
  await revealFeedback()
}
async function complete(taskId: string, approved: boolean, event: MouseEvent): Promise<void> {
  if (!canHandle(taskId)) return
  const comment = comments[taskId]?.trim()
  const item = inboxTasks.value.find(t => t.taskId === taskId) ?? startedItems.value.find(t => t.taskId === taskId)
  if (!item) return
  const summary = 'summary' in item ? item.summary : 'reply' in item ? item.reply : ''
  const action = approved ? '确认通过' : '确认驳回'
  const message = [
    action + '本次审批？',
    summary,
    '任务 ' + taskId,
    '当前认领人 ' + (('assignee' in item && item.assignee) || '未认领'),
    '流程 ' + (item.instanceId || '未提供'),
    '审批意见：' + (comment || '未填写'),
  ].filter(Boolean).join('\n')
  if (!await ask(message, action, { trigger: event.currentTarget })) return
  if (disposed || !canHandle(taskId) || comments[taskId]?.trim() !== comment ||
    (item !== inboxTasks.value.find(t => t.taskId === taskId) && item !== startedItems.value.find(t => t.taskId === taskId))) return
  const values: FormValues = { taskId, approved }
  if (comment) values.comment = comment
  const data = await exec(completeCap.value, values, `complete:${taskId}`)
  // HTTP 成功不能替代业务回执。兼容旧版按决定返回的终态，拒绝错单和未办结结果。
  const receipt = data as { instanceId?: string; approved?: boolean; status?: string; reply?: string } | null
  const terminal = receipt?.status === 'COMPLETED' || receipt?.status === (approved ? 'APPROVED' : 'REJECTED')
  if (item?.instanceId && receipt?.instanceId === item.instanceId && terminal && receipt.approved === approved) {
    actionNote.value = `任务 ${taskId} 已${approved ? '通过' : '驳回'}。`
    completed.add(taskId)
    const started = startedItems.value.find(t => t.taskId === taskId && t.instanceId === item.instanceId)
    if (started) {
      started.status = approved ? '已通过' : '已驳回'
      started.reply = asStr(receipt.reply)
    }
    notices?.completed(taskId)
    if (notices) void results.load()
    receiptId.value = item.instanceId
    keepList.value = true
    comments[taskId] = ''
  } else if (!actionError.value && !disposed) {
    uncertain.add(taskId)
    actionError.value = '无法确认任务 ' + taskId + ' 的审批结果，请先核对流程记录，避免重复提交。'
  }
  await loadInbox(false)
  await revealFeedback()
}

const canAct = computed(() => session.hasCredential && busyKey.value === null &&
  !!listGate.value?.allowed)
onMounted(() => { if (props.inboxOnly && canAct.value) void refreshInbox() })
const approveScopeHint = computed(() => {
  const scopes = tasksListCap.value?.requiredScopes ?? []
  return scopes.length ? scopes.join(' / ') : 'approve'
})
if (!props.inboxOnly) provideModuleDirectory()
</script>

<template>
  <EmptyState
    v-if="!module"
    variant="error"
    title="模块不存在"
    :description="`未找到模块「${moduleId}」。`"
  />

  <!-- 深链：单能力聚焦（沿用通用运行器，含 gate/curl/危险确认） -->
  <CapabilityRunner v-else-if="capId && focusedCap" :key="focusedCap.id" :cap="focusedCap" :workflow-task="workflowTask" :initial-flow-id="initialFlowId" :settled-refund-id="settledRefundId" @result="onRunnerResult" />

  <EmptyState
    v-else-if="capId && !focusedCap"
    variant="error"
    title="能力不存在"
    :description="`模块「${module.title}」下未找到能力「${capId}」。`"
  />

  <!-- 工作台着陆：发起 → 待办工作台(主从) → 实例 → 危险区 -->
  <div v-else class="wf" :class="{ 'wf--inbox': inboxOnly }">
    <ModuleHeader v-if="!inboxOnly" :module-id="moduleId" task-title="工作流" />
    <PageHeading v-else icon="review" title="审批待办" hint="核对申请内容和认领人，再决定如何处理。">
      <RouterLink to="/work/history">流程记录</RouterLink>
      <RouterLink to="/work/access">查看我的权限</RouterLink>
    </PageHeading>

    <!-- ① 发起退款流程（可折叠） -->
    <WorkbenchSection
      v-if="!inboxOnly && startCap"
      title="① 发起退款流程"
      subtitle="启动退款审批 BPMN；成功后返回的实例 / 任务会记入下方「本会话」列表，便于直接认领与审批。"
      collapsible
    >
      <CapabilityRunner :cap="startCap" :settled-refund-id="settledRefundId" @result="onRunnerResult" />

      <div v-if="startedItems.length" class="wf__started" aria-live="polite">
        <h3 class="wf__sub">本会话发起的实例 / 任务</h3>
        <ul class="wf__list">
          <li v-for="it in startedItems" :key="it.instanceId" class="wf__item">
            <div class="wf__item-main">
              <span v-if="it.status" class="wf__status">{{ it.status }}</span>
              <span v-if="it.deduplicated" class="wf__dedupe" title="幂等命中：未重复发起">去重命中</span>
              <code v-if="it.instanceId" class="wf__id">流程 {{ it.instanceId }}</code>
              <code v-if="it.taskId" class="wf__id">任务 {{ it.taskId }}</code>
              <span class="wf__at">{{ it.at }}</span>
            </div>
            <p v-if="it.reply" class="wf__reply">{{ it.reply }}</p>
            <div v-if="it.taskId && completeCap && !completed.has(it.taskId)" class="wf__row-actions">
              <input
                v-model="comments[it.taskId]"
                class="form-control wf__comment"
                type="text"
                placeholder="审批意见(可选)"
                :aria-label="`任务 ${it.taskId} 审批意见`"
              />
              <button
                v-if="claimCap"
                type="button"
                class="btn wf__btn"
                :disabled="!canHandle(it.taskId) || !stillListed(it)"
                @click="claim(it.taskId!)"
              >
                认领
              </button>
              <button
                type="button"
                class="btn btn--primary wf__btn"
                :disabled="!canHandle(it.taskId) || !stillListed(it)"
                @click="complete(it.taskId!, true, $event)"
              >
                通过
              </button>
              <button
                type="button"
                class="btn btn--danger wf__btn"
                :disabled="!canHandle(it.taskId) || !stillListed(it)"
                @click="complete(it.taskId!, false, $event)"
              >
                驳回
              </button>
            </div>
            <small v-if="it.taskId && !completed.has(it.taskId) && !busyKey && !stillListed(it)">
              当前待办中未核实这笔申请，请刷新待办或查看流程记录。
            </small>
          </li>
        </ul>
      </div>
    </WorkbenchSection>

    <!-- ② 待办清单（主从工作台：左列表 / 右详情+审批动作） -->
    <WorkbenchSection
      v-if="tasksListCap"
      :outcome="!busyKey && (actionError || actionNote || (inboxLoaded && inboxTasks))"
      :title="inboxOnly ? '待处理申请' : '② 待办清单'"
      subtitle="认领用于分工，其他有审批权限的成员仍可处理。"
    >
      <template #actions>
        <button type="button" class="btn btn--primary" ref="refreshButton" :disabled="!canAct" @click="refreshFromButton">
          {{ busyKey === 'list' ? '刷新中…' : '刷新待办' }}
        </button>
      </template>
      <template #notice>
        <InfoNote v-if="denied" tone="warning">{{ listGate?.reason || '当前身份无审批权限。' }} 如需处理，请联系组织管理员。</InfoNote>
        <InfoNote v-else-if="!inboxOnly" tone="warning">
          审批需要 <strong>{{ approveScopeHint }}</strong> 权限。仅处理当前租户的申请。
        </InfoNote>
        <ApprovalFeedback v-if="feedback && !inline" ref="feedbackPanel" v-bind="feedback" @verify="verifyDecision" />
      </template>

      <p v-if="!session.hasCredential" class="wf__nokey">请先登录后查看待办。</p>
      <details v-if="inboxOnly && !denied && session.hasCredential && detachedDrafts.length" class="saved-opinions">
        <summary>暂存的审批意见（{{ detachedDrafts.length }}）</summary>
        <p>{{ inboxLoaded ? '这些任务已不在当前待办中。' : '待办尚未加载成功。' }}意见仅保留在本页，离开前请核对。</p>
        <div v-for="id in detachedDrafts" :key="id" class="saved-opinion">
          <strong>任务 {{ id }}</strong>
          <p>{{ comments[id] }}</p>
          <button type="button" class="btn btn--ghost" :disabled="!!busyKey" @click="clearDraft(id, $event)">清除意见</button>
        </div>
      </details>

      <div v-if="!denied && (!inboxOnly || session.hasCredential)" :class="inboxOnly ? 'work inbox' : 'wf__md'">
        <!-- 主：待办清单 -->
        <div
          v-show="!inboxOnly || (!selectedTask && (inboxLoaded || busyKey || !actionError))"
          ref="listPanel" tabindex="-1" class="wf__master"
        >
          <div v-if="inboxOnly && inboxLoaded" class="wf__row-actions review-filters">
            <strong>租户待办 {{ inboxTasks.length }} · 待认领 {{ available }}</strong>
            <input class="form-control" v-model="search" type="search" placeholder="搜索任务、摘要或认领人" aria-label="搜索待办" />
            <label><input type="checkbox" v-model="unclaimed" /> 仅待认领</label>
            <label v-if="pendingDrafts || draftOnly"><input type="checkbox" v-model="draftOnly" /> 仅看有草稿（{{ pendingDrafts }}）</label>
            <span role="status" v-if="search || unclaimed || draftOnly">匹配 {{ visibleTasks.length }} 项</span>
            <button v-if="search || unclaimed || draftOnly" class="link" @click="clearFilters">清除筛选</button>
          </div>
          <Drawer v-if="inboxOnly && preview" title="申请摘要" @close="closePreview">
            <h3>{{ preview.name || '审批任务' }} · {{ preview.taskId }}</h3>
            <p>{{ preview.assignee || '待认领' }} · {{ preview.priority ? prioLabel(preview.priority) : '未标注优先级' }}</p>
            <p style="white-space: pre-wrap">{{ preview.summary || '暂无摘要' }}</p>
            <button class="btn" :disabled="!!busyKey" @click="selectTask(preview.taskId)">进入核对</button>
          </Drawer>
          <div v-if="inboxOnly && visibleTasks.length" class="scroll" tabindex="0" aria-label="租户审批列表">
          <ul v-if="isPhone" class="task-cards" aria-label="审批事项">
            <TaskCard v-for="t in taskPage" :key="t.taskId" :id="t.taskId"
              :title="t.name || '审批任务'" :flow="t.instanceId || undefined">
              <template #action>
                <button class="btn btn--ghost" :data-review="t.taskId" :disabled="!!busyKey"
                  :aria-label="'核对任务 ' + t.taskId" @click="selectTask(t.taskId)">核对</button>
              </template>
              <template #status>
                <span :class="t.assignee ? 'muted' : 'state'">{{ t.assignee ? '已认领 · ' + t.assignee : '待认领' }}</span>
                <span v-if="t.priority" class="wf__prio" :data-tone="prioTone(t.priority)">{{ prioLabel(t.priority) }}</span>
                <span v-if="comments[t.taskId]?.trim()" class="state">意见待提交</span>
              </template>
              <button class="link wf__summary" :aria-label="'查看摘要 ' + t.taskId + (t.summary ? ' · ' + t.summary : '')"
                @click="previewId = t.taskId">{{ t.summary || '查看摘要' }}</button>
            </TaskCard>
          </ul>
          <table v-else class="actions">
            <thead><tr><th>事项</th><th>认领状态</th><th>认领人</th><th>优先级</th><th>申请摘要</th><th>任务 ID</th><th>流程 ID</th><th>操作</th></tr></thead>
            <tbody><tr v-for="t in taskPage" :key="t.taskId">
              <td data-label="事项">{{t.name || '审批任务'}} <span class="state" v-if="comments[t.taskId]?.trim()">意见待提交</span></td>
              <td data-label="认领状态"><span :class="t.assignee ? 'muted' : 'state'">{{ t.assignee ? '已认领' : '待认领' }}</span></td>
              <td data-label="认领人">{{t.assignee || '—'}}</td>
              <td data-label="优先级">
                <span v-if="t.priority" class="wf__prio" :data-tone="prioTone(t.priority)">{{ prioLabel(t.priority) }}</span>
                <span v-else>—</span>
              </td>
              <td data-label="申请摘要"><button class="link wf__summary" :aria-label="'查看摘要 ' + t.taskId + (t.summary ? ' · ' + t.summary : '')" @click="previewId=t.taskId">{{t.summary || '查看摘要'}}</button></td>
              <td data-label="任务 ID">{{t.taskId}}</td><td data-label="流程 ID">{{t.instanceId || '—'}}</td>
              <td data-label="操作"><button class="link" :data-review="t.taskId" :disabled="!!busyKey" :aria-label="'核对任务 '+t.taskId" @click="selectTask(t.taskId)">核对</button></td>
            </tr></tbody>
          </table>
          </div>
          <ul v-else-if="visibleTasks.length" v-option-list class="wf__tasklist" aria-live="polite" role="listbox" aria-label="审批待办">
            <li v-for="t in taskPage" :key="t.taskId" role="presentation">
              <button
                type="button"
                class="wf__task"
                :class="{ 'is-selected': t.taskId === selectedTaskId }"
                role="option"
                :aria-selected="t.taskId === selectedTaskId"
                :disabled="!!busyKey"
                @click="selectTask(t.taskId)"
              >
                <span class="wf__task-top">
                  <span v-if="t.priority" class="wf__prio" :data-tone="prioTone(t.priority)">
                    {{ prioLabel(t.priority) }}
                  </span>
                  <strong class="wf__task-name">{{ t.name ?? '审批任务' }}</strong>
                </span>
                <code class="wf__id wf__id--block">任务 {{ t.taskId }}</code>
                <span v-if="t.assignee" class="wf__assignee">已认领 @{{ t.assignee }}</span>
                <span v-else class="wf__unassigned">未认领</span>
              </button>
            </li>
          </ul>
          <EmptyState
            v-else-if="inboxLoaded"
            variant="empty"
            icon="✅"
            :title="inboxTasks.length ? '无匹配待办' : '没有待办任务'"
            :description="inboxTasks.length ? '请调整筛选条件。' : '当前租户下暂无待认领 / 待处理的审批任务。'"
          />
          <p v-else-if="inboxOnly && busyKey" role="status">正在读取待办…</p>
          <EmptyState
            v-else-if="!inboxOnly || !actionError"
            variant="empty"
            icon="📥"
            title="尚未拉取待办"
            description="点击右上「刷新待办」拉取当前租户下的审批任务。"
          />
          <PageNav :size="listSize" label="审批待办" :page="page" :count="visibleTasks.length" :disabled="!!busyKey" @change="turnPage"/>
        </div>

        <!-- 从：任务详情 + 审批动作（桌面吸顶） -->
        <div v-if="!inboxOnly || selectedTask" class="wf__detail">
          <div v-if="selectedTask" ref="detailPanel" tabindex="-1" class="wf__detail-card">
            <button v-if="inboxOnly" class="link" :disabled="!!busyKey" @click="backToInbox">← 返回待办列表</button>
            <div class="review-layout">
              <div class="review-facts">
                <div class="wf__detail-head">
                  <span
                    v-if="selectedTask.priority"
                    class="wf__prio"
                    :data-tone="prioTone(selectedTask.priority)"
                  >
                    {{ prioLabel(selectedTask.priority) }}
                  </span>
                  <h3 class="wf__detail-title">{{ selectedTask.name ?? '审批任务' }}</h3>
                </div>
                <dl class="wf__kv">
                  <div class="wf__kv-row">
                    <dt>任务</dt>
                    <dd><code class="wf__id">{{ selectedTask.taskId }}</code></dd>
                  </div>
                  <div v-if="selectedTask.instanceId" class="wf__kv-row">
                    <dt>实例</dt>
                    <dd><code class="wf__id">{{ selectedTask.instanceId }}</code></dd>
                  </div>
                  <div class="wf__kv-row">
                    <dt>认领</dt>
                    <dd>
                      <span v-if="selectedTask.assignee" class="wf__assignee">@{{ selectedTask.assignee }}</span>
                      <span v-else class="wf__unassigned">未认领</span>
                    </dd>
                  </div>
                </dl>
                <div v-if="inboxOnly" class="review-summary">
                  <strong>申请摘要</strong>
                  <p>{{ selectedTask.summary || '未提供摘要，请核对原始申请。' }}</p>
                </div>
                <p v-else-if="selectedTask.summary" class="wf__reply">{{ selectedTask.summary }}</p>
              </div>
              <div class="review-editor">

                <label class="wf__comment-label">
                  审批意见（可选）
                  <textarea
                    v-model="comments[selectedTask.taskId]"
                    :disabled="!!busyKey"
                    class="form-control wf__comment-area"
                    rows="2"
                    placeholder="填写审批意见，将随「通过 / 驳回」一并提交…"
                    :aria-label="`任务 ${selectedTask.taskId} 审批意见`"
                  />
                </label>

                <div v-if="comments[selectedTask.taskId]?.trim()" class="wf__row-actions">
                  <small>意见仅暂存在当前页面，提交后才会生效。</small>
                  <button class="link" :disabled="!!busyKey" @click="clearDraft(selectedTask.taskId, $event)">清除意见</button>
                </div>
                <ApprovalFeedback v-if="feedback && inline" ref="feedbackPanel" v-bind="feedback" @verify="verifyDecision" />
                <div class="wf__detail-actions">
                  <button
                    v-if="claimCap && (!inboxOnly || !selectedTask.assignee)"
                    type="button"
                    class="btn wf__btn"
                    :disabled="!canHandle(selectedTask.taskId)"
                    @click="claim(selectedTask.taskId)"
                  >
                    {{ busyKey === `claim:${selectedTask.taskId}` ? '认领中…' : '认领' }}
                  </button>
                  <button
                    v-if="unclaimCap && (!inboxOnly || selectedTask.assignee)"
                    type="button"
                    class="btn wf__btn"
                    :disabled="!canHandle(selectedTask.taskId)"
                    @click="unclaim(selectedTask.taskId, $event)"
                  >
                    {{ busyKey === `unclaim:${selectedTask.taskId}` ? '处理中…' : '取消认领' }}
                  </button>
                  <span class="wf__actions-spacer" />
                  <button
                    v-if="completeCap"
                    type="button"
                    class="btn btn--primary wf__btn"
                    :disabled="!canHandle(selectedTask.taskId)"
                    @click="complete(selectedTask.taskId, true, $event)"
                  >
                    {{ busyKey === `complete:${selectedTask.taskId}` ? '提交中…' : '✓ 通过' }}
                  </button>
                  <button
                    v-if="completeCap"
                    type="button"
                    class="btn btn--danger wf__btn"
                    :disabled="!canHandle(selectedTask.taskId)"
                    @click="complete(selectedTask.taskId, false, $event)"
                  >
                    ✕ 驳回
                  </button>
                </div>
              </div>
            </div>
          </div>

          <EmptyState
            v-else
            variant="empty"
            icon="👈"
            title="选择一个待办任务"
            description="从待办清单中选择任务，在此查看详情并处理。"
          />
        </div>
      </div>
    </WorkbenchSection>

    <!-- ③ 实例查询 -->
    <WorkbenchSection
      v-if="!inboxOnly && instancesGetCap"
      title="③ 实例查询"
      subtitle="用上方列表中的 instanceId 查询流程实例状态与 reply。"
    >
      <CapabilityRunner :cap="instancesGetCap" />
    </WorkbenchSection>

    <!-- ④ 危险区（保持锁定） -->
    <WorkbenchSection
      v-if="!inboxOnly && purgeCap"
      title="④ 危险区"
      subtitle="合规删除会不可逆地清理工作流数据。"
    >
      <template #notice>
        <InfoNote tone="danger">
          <strong>破坏性操作，默认锁定。</strong> 仅可预览 / 复制 curl；如确需执行必须显式二次确认。需
          <strong>{{ (purgeCap.requiredScopes[0] ?? 'approve') }}</strong> scope。
        </InfoNote>
      </template>
      <CapabilityRunner :cap="purgeCap" />
    </WorkbenchSection>
  </div>
</template>

<style scoped>
.task-cards {
  list-style: none;
  margin: 0;
  padding: 0;
}

.saved-opinions {
  margin-block: var(--space-3);
  padding: var(--space-3) var(--space-4);
  background: var(--surface-2);
  border-radius: var(--radius);
  overflow-wrap: anywhere;
}
.saved-opinions summary {
  cursor: pointer;
  font-weight: 600;
  color: var(--primary);
}
.saved-opinions p {
  white-space: pre-wrap;
  margin-block: var(--space-2);
}
.saved-opinion {
  border-top: 1px solid var(--border);
  padding-block: var(--space-3);
}

.wf {
  max-width: var(--content-max);
  margin: 0 auto;
  padding: var(--space-6) var(--space-5);
}
.wf__sub {
  font-size: var(--fs-sm);
  font-weight: 700;
  color: var(--text-muted);
  margin-bottom: var(--space-2);
}
.wf__started {
  margin-top: var(--space-4);
}
.wf__list {
  list-style: none;
  margin: 0;
  padding: 0;
  overflow-wrap: anywhere;
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}
.wf__item {
  padding: var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--surface);
}
.wf__item-main {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
}
.wf__status {
  font-size: var(--fs-xs);
  font-weight: 700;
  padding: var(--unit-2) var(--space-2);
  border-radius: var(--radius-sm);
  color: var(--primary);
  background: var(--primary-soft);
  border: 1px solid var(--primary-border);
}
.wf__dedupe {
  font-size: var(--fs-xs);
  font-weight: 700;
  padding: var(--unit-2) var(--space-2);
  border-radius: var(--radius-sm);
  color: var(--warning);
  background: var(--warning-soft);
  border: 1px solid var(--warning-border);
}
/* 统一优先级徽章：P0=danger / P1=warning / P2=neutral */
.wf__prio {
  font-size: var(--fs-xs);
  font-weight: 700;
  padding: var(--unit-2) var(--space-2);
  border-radius: var(--radius-sm);
  color: var(--neutral);
  background: var(--neutral-soft);
  border: 1px solid var(--neutral-border);
}
.wf__prio[data-tone='danger'] {
  color: var(--danger);
  background: var(--danger-soft);
  border-color: var(--danger-border);
}
.wf__prio[data-tone='warning'] {
  color: var(--warning);
  background: var(--warning-soft);
  border-color: var(--warning-border);
}
.wf__id {
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
  background: var(--surface-2);
  padding: var(--unit-2) var(--unit-6);
  border-radius: var(--radius-sm);
}
.wf__id--block {
  display: inline-block;
  width: fit-content;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.wf__at {
  margin-left: auto;
  font-size: var(--fs-xs);
  color: var(--text-subtle);
}
.wf__assignee {
  font-size: var(--fs-xs);
  color: var(--stream);
}
.wf__unassigned {
  font-size: var(--fs-xs);
  color: var(--text-subtle);
}
.wf__reply {
  margin-top: var(--space-2);
  font-size: var(--fs-sm);
  color: var(--text-muted);
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
}
.wf__row-actions {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
  margin-top: var(--space-3);
}
.wf__comment {
  width: auto;
  flex: 1;
  min-width: var(--field-medium);
}
/* 手机档：放开定宽下限 */
@media (max-width: 640px) {
  .wf__comment {
    flex-basis: 100%;
    min-width: 0;
  }
}
.wf__btn {
  padding: var(--unit-6) var(--space-3);
}
.wf__nokey {
  font-size: var(--fs-sm);
  color: var(--warning);
  margin-bottom: var(--space-3);
}

.wf--inbox :deep(.wb-sec__title) { font-size:clamp(var(--type-section),2vw,var(--fs-2xl)); }
.work.inbox { padding:0; max-width:none; min-width:0; }
.inbox .wf__master {
  background:var(--surface);
  padding:clamp(var(--space-4),2vw,var(--unit-20));
  border:1px solid var(--border);
  border-radius:var(--radius-lg);
}
.inbox .wf__master input[type=search] { width:auto; flex:1 1 var(--field-long); min-width:0; }
.inbox .wf__detail-card { background:var(--surface); box-shadow:none; }
.inbox .review-filters label {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
  cursor: pointer;
}
.inbox .review-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-4);
  margin-top: var(--space-4);
  overflow-wrap: anywhere;
}
.inbox .review-facts .wf__detail-head,
.inbox .review-editor .wf__comment-label {
  margin-top: 0;
}
.inbox .review-summary {
  background: var(--surface-2);
  padding: var(--space-3);
  border-radius: var(--radius);
}
.inbox .review-summary p {
  margin-top: var(--space-1);
  white-space: pre-wrap;
}
.inbox .review-editor textarea { min-height: var(--space-8); }
.review-editor .approval-feedback { margin-top: var(--space-3); }
@media (min-width: 1024px) {
  .inbox .review-layout {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1.25fr);
    gap: var(--space-5);
  }
  .inbox .review-editor {
    border-inline-start: 1px solid var(--border);
    padding-inline-start: var(--space-5);
  }
}
.inbox .wf__detail-card code { overflow-wrap:anywhere; }
.inbox .wf__detail { position:static; }
.inbox .wf__detail-head { margin-top: var(--space-4); }
.inbox .actions td:nth-child(5) { min-width:var(--field-medium); }
/* ── 主从工作台布局 ── */
.wf__md {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.25fr);
  gap: var(--space-4);
  align-items: start;
}
.wf__master {
  min-width: 0;
}
.wf__summary {
  text-align: left;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
}
.wf__master .wf__row-actions { margin: 0 0 var(--space-3); }
.wf__tasklist {
  padding: var(--unit-2);
  margin: 0;
  max-height: 50vh;
  overflow: auto;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}
/* 列表项：实底玻璃卡（不叠 blur），选中态 inset primary 高亮 */
.wf__task {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  width: 100%;
  text-align: left;
  padding: var(--space-3);
  border: 1px solid var(--glass-border);
  border-radius: var(--radius);
  background: var(--glass-bg);
  cursor: pointer;
  transition: border-color var(--dur) var(--ease), box-shadow var(--dur) var(--ease),
    background var(--dur) var(--ease);
}
.wf__task:hover {
  border-color: var(--primary-border);
  background: var(--surface);
}
.wf__task.is-selected {
  border-color: var(--primary);
  box-shadow: inset 0 0 0 1px var(--primary);
  background: var(--primary-soft);
}
.wf__task-top {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}
.wf__task-name {
  font-size: var(--fs-sm);
  color: var(--text);
}

/* 详情面：桌面吸顶；玻璃强面（少数大面允许 blur） */
.wf__detail {
  min-width: 0;
}
.wf__detail-card {
  padding: var(--space-4);
  border: 1px solid var(--glass-border);
  border-radius: var(--radius-lg);
  background: var(--glass-bg-strong);
  -webkit-backdrop-filter: blur(var(--glass-blur)) saturate(1.4);
  backdrop-filter: blur(var(--glass-blur)) saturate(1.4);
  box-shadow: var(--shadow-glass);
}
.wf__detail-head {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}
.wf__detail-title {
  font-size: var(--fs-lg);
  font-weight: 700;
}
.wf__kv {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}
.wf__kv-row {
  display: flex;
  align-items: baseline;
  gap: var(--space-3);
}
.wf__kv-row dt {
  flex-shrink: 0;
  width: var(--term-width);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
}
.wf__kv-row dd {
  min-width: 0;
  word-break: break-all;
}
.wf__comment-label {
  display: block;
  margin-top: var(--space-3);
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
.wf__comment-area {
  margin-top: var(--unit-6);
  width: 100%;
  resize: vertical;
}
.wf__detail-actions {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
  margin-top: var(--space-4);
}
.wf__actions-spacer {
  flex: 1;
  min-width: var(--space-4);
}

@media (min-width: 1024px) {
  .wf__detail {
    position: sticky;
    top: var(--space-4);
  }
}
@media (max-width: 1023px) {
  .wf__md {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
