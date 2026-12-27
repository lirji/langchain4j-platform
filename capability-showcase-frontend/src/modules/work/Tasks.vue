<script setup lang="ts">
import { useBreakpoint } from '../../composables/useBreakpoint'
import TaskCard from '../_shared/TaskCard.vue'
import { focusRecord, useTaskFocus } from '../_shared/taskFocus'
const { isPhone } = useBreakpoint()
import PageHeading from '../_shared/PageHeading.vue'
import { useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import PageNav from '../_shared/PageNav.vue'
import Drawer from './Drawer.vue'
import { usePageSize } from './preferences'
import SizeSelect from './SizeSelect.vue'
const pageSize = usePageSize()
import { computed, ref, watch, nextTick } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { active, statuses, taskName, listJobs, useRead, type Job } from './read'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { useSessionStore } from '../../stores/session'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useAbortable } from '../../composables/useAbortable'

const route = useRoute()
const router = useRouter()
const session = useSessionStore()
import { useWorkspacePermissions } from './permissions'
import { submitTaskAction, supportsRetry, taskPath } from './taskActions'
const { can } = useWorkspacePermissions()
const cancelRequest = useAbortable()
function canRetry(job: Job) {
  return supportsRetry(job) && can('agent')
}
import { useNoticeUpdates } from './feed'
const notices = useNoticeUpdates()
const jobs = useRead(listJobs)
watch(jobs.data, value => { if (value) notices?.jobs(value) })
const search = ref(String(route.query.q || ''))
watch(
  () => route.query.q,
  (v) => {
    if ((v || '') !== search.value.trim()) search.value = String(v || '')
  },
)
const selected = computed(() => (typeof route.query.id === 'string' ? route.query.id : ''))
const status = computed(() => String(route.query.status ?? ''))
const kind = computed(() => String(route.query.kind ?? ''))
const kinds = computed(() => Array.from(new Set(jobs.data.value?.map((t) => t.kind))).sort())
const matching = computed(() =>
  (jobs.data.value || []).filter(
    (t) =>
      (!kind.value || t.kind === kind.value) &&
      [t.taskId, t.kind, taskName(t.kind)].some((v) =>
        v?.toLowerCase().includes(search.value.trim().toLowerCase()),
      ),
  ),
)
function matchesStatus(task: Job, code: string) {
  return code === 'active' ? active(task) : !code || task.status === code
}
const filtered = computed(() => matching.value.filter((task) => matchesStatus(task, status.value)))
const shortcuts = computed(() =>
  Object.entries({ '': '全部', active: '进行中', FAILED: '失败', SUCCEEDED: '已完成' }).map(
    ([code, label]) => ({
      code,
      label,
      count: matching.value.filter((task) => matchesStatus(task, code)).length,
    }),
  ),
)
const last = computed(() => Math.max(1, Math.ceil(filtered.value.length / pageSize.value)))
const page = computed(() => Math.min(last.value, Math.max(1, Math.floor(Number(route.query.page)) || 1)))
function filter(key: string, value: string) {
  void router.replace({
    query: {
      ...route.query,
      page: undefined,
      q: search.value.trim() || undefined,
      [key]: value || undefined,
    },
  })
}
const position = computed(() => filtered.value.findIndex((t) => t.taskId === selected.value))
const taskList = ref<HTMLElement>()
useTaskFocus(taskList, isPhone)
const taskNav = ref<HTMLElement>()
const listState = ref<HTMLElement>()
const searchField = ref<HTMLInputElement>()
const detailReport = ref<HTMLElement>()
const detailState = ref<HTMLElement>()
const batchReport = ref<HTMLElement>()
let lastIndex = 0
watch([selected, position], ([id, index], [previous]) => {
  if (id && id !== previous) lastIndex = 0
  if (index >= 0) lastIndex = index % pageSize.value
})

// 发起按钮可能已禁用或移除。仅在焦点仍由本次操作持有时移交，保留用户另选的控件。
function reveal(target: HTMLElement | undefined, origin: Element | null = null, block: ScrollLogicalPosition = 'center') {
  const active = document.activeElement
  if (!target?.isConnected || (active !== document.body && active !== origin && active !== target)) return
  if (block === 'nearest') return focusRecord(target)
  target.focus({ preventScroll: true })
  target.scrollIntoView?.({ block, inline: 'nearest' })
}
let receiptLink: HTMLElement | null = null
function rememberReceipt(event: MouseEvent) {
  if (!event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey)
    receiptLink = event.currentTarget as HTMLElement
}
async function browse(step: number) {
  const index = position.value + step
  const target = filtered.value[index]
  if (position.value < 0 || !target || cancelling.value) return
  const nextPage = Math.floor(index / pageSize.value) + 1
  await router.replace({
    query: { ...route.query, id: target.taskId, page: nextPage > 1 ? nextPage : undefined },
  })
  await nextTick()
  if (selected.value !== target.taskId) return
  taskNav.value?.closest('dialog')?.scrollTo?.(0, 0)
  const buttons = taskNav.value?.querySelectorAll('button')
  if (buttons?.[step > 0 ? 1 : 0]?.disabled) buttons[step > 0 ? 0 : 1]?.focus()
}
// 刷新会移除列表。无论先关详情还是先收到回执，等本次读取结束后再定位到同一行或相邻项。
let returnRow: { id: string; index: number } | undefined
function rowLinks() {
  return Array.from(taskList.value?.querySelectorAll<HTMLElement>('[data-task]') ?? [])
}
watch(jobs.busy, busy => {
  if (!busy || selected.value) return
  const link = document.activeElement
  if (!(link instanceof HTMLElement) || !link.dataset.task || !taskList.value?.contains(link)) return
  returnRow = { id: link.dataset.task, index: rowLinks().indexOf(link) }
})
watch(
  [selected, jobs.busy],
  ([id, busy], [previous]) => {
    if (id) {
      returnRow = undefined
      return
    }
    if (previous) {
      const origin = receiptLink
      receiptLink = null
      if (origin?.isConnected && origin.dataset.receipt === previous) {
        focusRecord(origin)
        return
      }
      returnRow = { id: previous, index: lastIndex }
    }
    if (!returnRow) return
    const { id: task, index } = returnRow
    const links = rowLinks()
    const link = links.find(el => el.dataset.task === task) ?? links[Math.min(index, links.length - 1)]
    reveal(link ?? listState.value ?? searchField.value, previous ? document.activeElement : null, 'nearest')
    if (!busy) returnRow = undefined
  },
  { flush: 'post' },
)
const cancelling = ref(false)
const notice = ref<{ text: string; warning?: boolean }>()
// 同一任务关闭又重开后 ID 相同，不能让上一次的回执导航到派生任务。
let detailVersion = 0
const unknownReceipt = '无法确认操作结果，请先刷新任务列表核对，再决定是否重试。'
const detail = useRead(async (ctx) => {
  const task = await governanceJson<Job>(taskPath(selected.value), ctx)
  if (!task || task.taskId !== selected.value) throw new Error('任务详情不匹配')
  return task
}, false)
watch(
  selected,
  (id) => {
    detailVersion++
    notice.value = undefined
    if (id) {
      void detail.load()
    } else detail.reset()
  },
  { immediate: true },
)
async function refreshDetail() {
  const version = detailVersion
  const origin = document.activeElement
  notice.value = undefined
  await detail.load()
  await nextTick()
  if (version === detailVersion) reveal(detailState.value, origin)
}

async function actOnTask(job: Job, retry: boolean, event: MouseEvent) {
  const version = detailVersion
  const ready = () => version === detailVersion && selected.value === job.taskId &&
    detail.data.value === job && !cancelling.value && (retry ? canRetry(job) : active(job))
  if (!ready()) return
  const trigger = event.currentTarget
  const accepted = retry
    ? await ask('确认重试任务 ' + job.taskId + '？沿用原始输入，可能产生费用，不重复发送回调。', '确认重试', { trigger })
    : await ask('确认取消任务 ' + job.taskId + '？', '确认取消任务', { back: '保留任务', trigger })
  if (!accepted || !ready()) return
  forgetSubmitted([job])
  const origin = document.activeElement
  const { signal } = cancelRequest.fresh()
  cancelling.value = true
  notice.value = { text: retry ? '正在提交重试请求…' : '正在提交取消请求…' }
  void nextTick(() => { if (version === detailVersion) reveal(detailReport.value, origin) })
  try {
    const id = await submitTaskAction(job, retry, session.runContext(signal))
    if (signal.aborted || version !== detailVersion) return
    if (!id) notice.value = { text: unknownReceipt, warning: true }
    else if (!retry) notice.value = { text: '已收到取消回执，请核对下方任务状态。' }
    else {
      await router.push({ query: { ...route.query, id } })
      if (signal.aborted || selected.value !== id || detailVersion !== version + 1) return
      notice.value = { text: '已定位重试任务，请核对执行状态。' }
      await nextTick()
      reveal(detailReport.value)
    }
  } catch (e) {
    if (!signal.aborted && version === detailVersion) {
      notice.value = { text: humanizeError(e) + ' 请核对最新状态。', warning: true }
    }
  } finally {
    cancelling.value = false
    if (!signal.aborted) {
      if (!retry && selected.value === job.taskId) void detail.load()
      void jobs.load()
    }
  }
}
import { useDesk } from './desk'
import ResultTable from '../_shared/ResultTable.vue'
const batch = ref<string[]>([]),
  batchLog = useDesk('tasks-log', () => ref<Record<string, string>[]>([]))
const pending = ref(0)
const batchSummary = ref<{ action: string; confirmed: number; unchecked: number; skipped: number }>()
const pageTasks = computed(() =>
  filtered.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
)
function actionable(t: Job) {
  return active(t) || canRetry(t)
}
const pageIds = computed(() => pageTasks.value.filter(actionable).map((job) => job.taskId))
const selectedCount = computed(() => pageIds.value.filter((id) => batch.value.includes(id)).length)
function selectPage() {
  const ids = new Set(batch.value)
  const remove = selectedCount.value === pageIds.value.length
  for (const id of pageIds.value) {
    if (remove) ids.delete(id)
    else ids.add(id)
  }
  batch.value = [...ids]
}
// 只跨刷新保留同一任务的同一操作。进行中变失败后，原取消意图不能变成付费重试。
const dropped = ref(0)
const previous = new Map<string, { kind: string; active: boolean }>()
function clearSelection() {
  batch.value = []
  previous.clear()
  dropped.value = 0
}
function forgetSubmitted(targets: Job[]) {
  const ids = new Set(targets.map(t => t.taskId))
  for (const id of ids) previous.delete(id)
  batch.value = batch.value.filter(id => !ids.has(id))
  dropped.value = 0
}
watch(jobs.data, (items, before) => {
  if (!items) {
    if (before) {
      previous.clear()
      for (const task of before) {
        if (batch.value.includes(task.taskId)) {
          previous.set(task.taskId, { kind: task.kind, active: active(task) })
        }
      }
    }
    return
  }
  const count = batch.value.length
  batch.value = filtered.value.filter(task => {
    const old = previous.get(task.taskId)
    return old && old.kind === task.kind && old.active === active(task) && actionable(task)
  }).map(task => task.taskId)
  dropped.value = count - batch.value.length
  previous.clear()
}, { flush: 'sync' })
watch([() => search.value.trim(), kind, status], clearSelection)
const chosen = computed(() => filtered.value.filter(task => batch.value.includes(task.taskId)))
const cancellable = computed(() => chosen.value.filter(active))
const retryable = computed(() => chosen.value.filter(canRetry))
async function dispatch(retry: boolean, event: MouseEvent) {
  const source = jobs.data.value
  const selection = batch.value
  const targets = retry ? retryable.value : cancellable.value
  if (!targets.length || cancelling.value) return
  const skipped = batch.value.length - targets.length
  if (
    !(await ask(
      (retry ? '重新派发只读任务，可能产生费用' : '取消进行中的任务') +
        ' · ' +
        targets.length +
        ' 项' + (skipped ? '，跳过 ' + skipped + ' 项' : '') + '。\n' +
        targets.map((t) => t.taskId).join('、'),
      retry ? '批量重试' : '批量取消',
      { back: retry ? '取消' : '保留任务', trigger: event.currentTarget },
    ))
  )
    return
  if (cancelling.value || source !== jobs.data.value || selection !== batch.value ||
      targets.some(t => retry ? !canRetry(t) : !active(t))) return
  // 已提交的任务即使回执未知也不自动勾回。仅保留本次明确跳过的任务。
  forgetSubmitted(targets)
  const { signal } = cancelRequest.fresh()
  cancelling.value = true
  const origin = document.activeElement
  pending.value = targets.length
  batchSummary.value = undefined
  void nextTick(() => reveal(batchReport.value, origin))
  let confirmed = 0
  try {
    for (const t of targets) {
      if (signal.aborted) return
      let result = unknownReceipt
      let linkedId = t.taskId
      try {
        const id = await submitTaskAction(t, retry, session.runContext(signal))
        if (id) {
          confirmed++
          linkedId = id
          result = retry ? '已返回重试任务，请查看执行状态' : '已取消'
        }
      } catch (e) {
        result = humanizeError(e) + '，重试前请核对'
      }
      if (signal.aborted) return
      batchLog.value = [
        {
          查看任务: linkedId,
          时间: knowledgeDate(new Date().toISOString()),
          原任务: t.taskId,
          操作: retry ? '重试' : '取消',
          回执: result,
        },
        ...batchLog.value,
      ].slice(0, 100)
      pending.value--
    }
    batchSummary.value = {
      action: retry ? '批量重试' : '批量取消',
      confirmed,
      unchecked: targets.length - confirmed,
      skipped,
    }
  } finally {
    cancelling.value = false
    if (!signal.aborted) void jobs.load()
  }
}
function refresh() {
  void jobs.load()
  if (selected.value) void detail.load()
}
function reset() {
  search.value = ''
  void router.replace({ query: {} })
}
</script>
<template>
  <div class="work">
    <PageHeading icon="tasks" title="我的任务" hint="当前账号的异步任务 · 北京时间">
      <div class="row">
        <RouterLink to="/m/tasks">开发者工具</RouterLink>
        <button class="btn btn--ghost" :disabled="jobs.busy.value || cancelling" @click="refresh">
          刷新
        </button>
      </div>
    </PageHeading>
    <Drawer
      v-if="selected"
      title="任务详情"
      @close="router.replace({ query: { ...route.query, id: undefined } })"
    >
      <nav v-if="position >= 0" ref="taskNav" class="line task-nav" aria-label="浏览筛选结果">
        <span role="status">第 {{ position + 1 }} / {{ filtered.length }} 项</span>
        <div class="row" v-if="filtered.length > 1">
          <button
            type="button"
            class="btn btn--ghost"
            :disabled="cancelling || position === 0"
            @click="browse(-1)"
          >
            上一项
          </button>
          <button
            type="button"
            class="btn btn--ghost"
            :disabled="cancelling || position === filtered.length - 1"
            @click="browse(1)"
          >
            下一项
          </button>
        </div>
      </nav>
      <p
        v-if="notice"
        ref="detailReport"
        tabindex="-1"
        :class="notice.warning ? 'problem' : 'task-feedback'"
        :role="notice.warning ? 'alert' : 'status'"
      >{{ notice.text }}</p>
      <div v-if="detail.error.value" ref="detailState" tabindex="-1" class="line problem" role="alert">
        {{ detail.error.value }}
        <button class="link" :disabled="cancelling" @click="refreshDetail">重新加载详情</button>
      </div>
      <p v-else-if="detail.busy.value" role="status">正在读取任务 {{ selected }}…</p>
      <div v-else-if="detail.data.value" class="stack">
        <div ref="detailState" class="line" tabindex="-1">
          <strong class="task-title">{{ taskName(detail.data.value.kind) }}</strong>
          <span class="state" :data-status="detail.data.value.status">{{
            statuses[detail.data.value.status] || detail.data.value.status
          }}</span>
        </div>
        <dl class="task-meta">
          <div>
            <dt>任务 ID</dt>
            <dd>
              <code>{{ selected }}</code>
            </dd>
          </div>
          <div>
            <dt>类型代码</dt>
            <dd>
              <code>{{ detail.data.value.kind }}</code>
            </dd>
          </div>
          <div>
            <dt>创建时间</dt>
            <dd>{{ knowledgeDate(detail.data.value.createdAt) }}</dd>
          </div>
          <div>
            <dt>最后更新</dt>
            <dd>{{ knowledgeDate(detail.data.value.updatedAt) }}</dd>
          </div>
        </dl>
        <div class="line">
          <small>时间均为北京时间</small>
          <button class="link" :disabled="cancelling" @click="refreshDetail">刷新详情</button>
        </div>
        <div v-if="detail.data.value.error && detail.data.value.status === 'CANCELLED'" class="task-meta">
          <strong>取消原因</strong>
          <p>{{ detail.data.value.error === 'cancelled by user' ? '用户主动取消' : detail.data.value.error }}</p>
        </div>
        <div v-else-if="detail.data.value.error" class="problem task-failure">
          <strong>{{ detail.data.value.status === 'FAILED' ? '失败原因' : '任务提示' }}</strong>
          <p>{{ detail.data.value.error }}</p>
        </div>
        <strong v-if="detail.data.value.result != null">执行结果</strong>
        <pre v-if="detail.data.value.result != null">{{
          typeof detail.data.value.result === 'string'
            ? detail.data.value.result
            : JSON.stringify(detail.data.value.result, null, 2)
        }}</pre>
        <p v-if="supportsRetry(detail.data.value) && !can('agent')" class="muted">
          重试需要智能体权限。<RouterLink to="/work/access">查看本人权限</RouterLink>
        </p>
        <div class="row">
          <RouterLink :to="{ path: '/m/tasks/async.stream', query: { taskId: selected } }"
            >查看事件流</RouterLink
          >
          <button
            v-if="canRetry(detail.data.value)"
            class="btn btn--primary"
            :disabled="cancelling"
            @click="actOnTask(detail.data.value, true, $event)"
          >
            重试只读任务
          </button>
          <button
            v-if="active(detail.data.value)"
            class="btn btn--danger"
            :disabled="cancelling"
            @click="actOnTask(detail.data.value, false, $event)"
          >
            取消任务
          </button>
        </div>
      </div>
    </Drawer>
    <section class="box" :aria-busy="jobs.busy.value">
      <div
        v-if="jobs.data.value"
        class="task-switch"
        role="group"
        aria-label="按状态筛选当前搜索和类型中的任务"
      >
        <button
          v-for="item in shortcuts"
          :key="item.code"
          type="button"
          :aria-pressed="status === item.code"
          @click="filter('status', item.code)"
        >
          {{ item.label }} <strong>{{ item.count }}</strong>
        </button>
      </div>
      <div class="row toolbar">
        <input
          ref="searchField"
          v-model="search"
          type="search"
          placeholder="搜索任务 ID 或类型"
          aria-label="搜索任务 ID 或类型"
          @input="filter('page', '')"
        />
        <select
          :value="status"
          aria-label="任务状态"
          @change="filter('status', ($event.target as HTMLSelectElement).value)"
        >
          <option value="">全部状态</option>
          <option value="active">进行中</option>
          <option v-for="(name, code) in statuses" :key="code" :value="code">{{ name }}</option>
        </select>
        <select
          :value="kind"
          aria-label="任务类型"
          @change="filter('kind', ($event.target as HTMLSelectElement).value)"
        >
          <option value="">全部类型</option>
          <option v-for="k in kinds" :key="k" :value="k">
            {{ taskName(k) }}{{ taskName(k) !== k ? ' (' + k + ')' : '' }}
          </option>
        </select>
        <SizeSelect v-model="pageSize" @change="filter('page', '')" /><button class="link" @click="reset">
          重置
        </button>
      </div>
      <div v-if="pending || batchLog.length" class="receipts">
        <div ref="batchReport" role="status" tabindex="-1">
          <strong v-if="pending">正在处理批量操作，剩余 {{ pending }} 项</strong>
          <template v-else-if="batchSummary">
            <strong>{{ batchSummary.action }} · 已确认 {{ batchSummary.confirmed }} 项</strong>
            <span v-if="batchSummary.unchecked" class="unchecked">待核对 {{ batchSummary.unchecked }} 项</span>
            <span v-if="batchSummary.skipped" class="muted">跳过 {{ batchSummary.skipped }} 项</span>
          </template>
        </div>
        <details v-if="batchLog.length">
          <summary>本次会话批量操作记录 · {{ batchLog.length }}</summary>
          <p class="muted">保留最近 100 条回执。重试已确认时，点击任务 ID 查看重试任务，其余记录打开原任务。</p>
          <ResultTable :rows="batchLog">
            <template #first="{ row }">
              <RouterLink
                :data-receipt="row.查看任务"
                :to="{ query: { ...route.query, id: String(row.查看任务) } }"
                @click="rememberReceipt"
              >{{ row.查看任务 }}</RouterLink>
            </template>
          </ResultTable>
        </details>
      </div>
      <p v-if="dropped" class="muted selection-note" role="status">
        刷新后有 {{ dropped }} 项不再可见或操作条件已变，已移出选择。
      </p>
      <div v-if="batch.length && !pending" class="row selection-note">
        <span role="status" v-if="jobs.data.value">
          当前筛选共选中 {{ batch.length }} 项<span v-if="batch.length > selectedCount">，其中 {{ batch.length - selectedCount }} 项在其他页</span>
        </span>
        <span v-else role="status">已保留 {{ batch.length }} 项，列表恢复后重新核对。</span>
        <button
          class="link"
          v-if="cancellable.length"
          :disabled="cancelling"
          @click="dispatch(false, $event)"
        >
          取消进行中的任务（{{ cancellable.length }}）
        </button>
        <button
          class="link"
          v-if="retryable.length"
          :disabled="cancelling"
          @click="dispatch(true, $event)"
        >
          重试失败的只读任务（{{ retryable.length }}）
        </button>
        <button class="link" :disabled="cancelling" @click="clearSelection">清空选择</button>
      </div>
      <div v-if="jobs.error.value" ref="listState" tabindex="-1" class="line problem" role="alert">
        {{ jobs.error.value }}
        <button v-if="session.hasCredential" class="link" @click="refresh">重试</button>
        <RouterLink v-else :to="{ path: '/login', query: { redirect: route.fullPath } }"
          >前往登录</RouterLink
        >
      </div>
      <div v-else-if="!filtered.length" ref="listState" tabindex="-1" class="empty" role="status">
        <p v-if="jobs.busy.value">正在加载…</p>
        <template v-else-if="search || status || kind">
          <p>没有符合条件的任务</p>
          <button class="link" @click="reset">清除筛选</button>
        </template>
        <p v-else>还没有异步任务。提交任务后，可以在这里查看进度和结果。</p>
      </div>
      <template v-else>
        <div class="line task-range">
          <label>
            <input
              type="checkbox"
              aria-label="选择本页可操作任务"
              :checked="!!pageIds.length && selectedCount === pageIds.length"
              :indeterminate="selectedCount > 0 && selectedCount < pageIds.length"
              :disabled="cancelling || !pageIds.length"
              @change="selectPage"
            />
            选择本页可操作任务（{{ pageIds.length }}）
          </label>
          <small role="status">符合条件 {{ filtered.length }} 项</small>
        </div>
        <div ref="taskList" class="scroll" tabindex="0" aria-label="任务列表">
          <ul v-if="isPhone" class="task-cards" aria-label="任务">
            <TaskCard v-for="t in pageTasks" :key="t.taskId" :id="t.taskId" :title="taskName(t.kind)">
              <template #select>
                <label class="task-select">
                  <input v-model="batch" type="checkbox" :aria-label="'选择任务 ' + t.taskId"
                    :disabled="cancelling || !actionable(t)" :value="t.taskId" />
                </label>
              </template>
              <template #action>
                <RouterLink class="btn btn--ghost" :data-task="t.taskId"
                  :aria-label="(t.status === 'FAILED' ? '查原因' : '详情') + ' · ' + t.taskId"
                  :to="{ query: { ...route.query, id: t.taskId } }"
                  @click="selected === t.taskId && detail.load()">{{ t.status === 'FAILED' ? '查原因' : '详情' }}</RouterLink>
              </template>
              <template #status>
                <span class="state" :data-status="t.status">{{ statuses[t.status] || t.status }}</span>
              </template>
              <template #time>
                <span>创建时间 {{ knowledgeDate(t.createdAt) }}</span>
                <span>更新时间 {{ knowledgeDate(t.updatedAt) }}</span>
              </template>
            </TaskCard>
          </ul>
          <table v-else class="actions task-table">
            <thead>
              <tr>
                <th scope="col">选择</th>
                <th>任务类型</th>
                <th>任务 ID</th>
                <th>状态</th>
                <th>创建时间</th>
                <th>更新时间</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="t in pageTasks" :key="t.taskId">
                <td data-label="选择">
                  <label class="task-select">
                    <input
                      type="checkbox"
                      :aria-label="'选择任务 ' + t.taskId"
                      v-model="batch"
                      :disabled="cancelling || !actionable(t)"
                      :value="t.taskId"
                    />
                  </label>
                </td>
                <td data-label="任务类型" :title="t.kind">{{ taskName(t.kind) }}</td>
                <td data-label="任务 ID">{{ t.taskId }}</td>
                <td data-label="状态">
                  <span class="state" :data-status="t.status">{{ statuses[t.status] || t.status }}</span>
                </td>
                <td class="task-date" data-label="创建时间">{{ knowledgeDate(t.createdAt) }}</td>
                <td class="task-date" data-label="更新时间">{{ knowledgeDate(t.updatedAt) }}</td>
                <td data-label="操作">
                  <RouterLink
                    :data-task="t.taskId"
                    :aria-label="(t.status === 'FAILED' ? '查原因' : '详情') + ' · ' + t.taskId"
                    :to="{ query: { ...route.query, id: t.taskId } }"
                    @click="selected === t.taskId && detail.load()"
                    >{{ t.status === 'FAILED' ? '查原因' : '详情' }}</RouterLink
                  >
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <PageNav
          :size="pageSize"
          label="任务"
          :page="page"
          :count="filtered.length"
          @change="filter('page', String($event))"
        />
      </template>
    </section>
  </div>
</template>

<style scoped>
.task-date {
  overflow-wrap: normal;
  font-variant-numeric: tabular-nums;
}
/* 平板上给日期留出自然换行的宽度，避免操作列遮住更新日期。 */
@media (min-width: 641px) and (max-width: 1023px) {
  .work .task-table :is(td, th) {
    min-width: var(--column-compact);
    padding-inline: var(--unit-6);
  }
  .work .task-table :is(td, th):is(:first-child, :nth-child(4), :last-child) {
    min-width: 0;
    width: 1%;
    white-space: nowrap;
  }
}
.task-select {
  display: inline-grid;
  place-items: center;
  min-width: var(--control-h);
  min-height: var(--control-h);
}
.task-cards {
  list-style: none;
  margin: 0;
  padding: 0;
}

.work .selection-note {
  margin-block: var(--space-3);
}
.receipts {
  margin-block: var(--space-3);
  padding: var(--space-3);
  background: var(--surface-2);
  border-radius: var(--radius);
}
.receipts [role='status'] {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
.receipts summary {
  padding-block: var(--space-2);
  color: var(--primary);
}
.unchecked {
  background: var(--warning-soft);
  color: var(--warning);
  border-radius: var(--radius);
  padding: var(--space-1) var(--space-2);
}
.task-nav {
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}
.work .task-feedback {
  padding: var(--space-3);
  margin-block: var(--space-3);
  border-radius: var(--radius);
  color: var(--primary);
  background: var(--primary-soft);
}
.task-title {
  font-size: var(--fs-lg);
}
.task-meta {
  margin: 0;
  display: grid;
  gap: var(--space-3);
  padding: var(--space-4);
  border-radius: var(--radius);
  background: var(--surface-2);
}
.task-meta div {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr);
  align-items: baseline;
  gap: var(--space-3);
}
.task-meta dt {
  color: var(--text-muted);
}
.task-meta dd {
  text-align: end;
  margin: 0;
  overflow-wrap: anywhere;
}
.task-meta code {
  font-size: var(--fs-sm);
}
.task-failure p {
  white-space: pre-wrap;
}
@media (max-width: 640px) {
  .task-meta div {
    grid-template-columns: minmax(0, 1fr);
    gap: var(--space-1);
  }
  .task-meta dd {
    text-align: start;
  }
}
</style>
