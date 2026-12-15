<script setup lang="ts">
import { useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import PageNav from '../_shared/PageNav.vue'
import Drawer from './Drawer.vue'
import { usePageSize } from './preferences'
import SizeSelect from './SizeSelect.vue'
const pageSize = usePageSize()
import { computed, ref, watch } from 'vue'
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
const cancelRequest = useAbortable()
const jobs = useRead(listJobs)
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
const filtered = computed(() =>
  (jobs.data.value || []).filter(
    (t) =>
      (status.value === 'active' ? active(t) : !status.value || t.status === status.value) &&
      (!kind.value || t.kind === kind.value) &&
      [t.taskId, t.kind, taskName(t.kind)].some((v) =>
        v?.toLowerCase().includes(search.value.trim().toLowerCase()),
      ),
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
const cancelling = ref(false)
const notice = ref('')
function path(id: string) {
  if (!id || id === '.' || id === '..' || id.length > 200) throw new Error('任务标识无效')
  return '/async/tasks/' + encodeURIComponent(id)
}
const detail = useRead(async (ctx) => {
  const task = await governanceJson<Job>(path(selected.value), ctx)
  if (!task || task.taskId !== selected.value) throw new Error('任务详情不匹配')
  return task
}, false)
watch(
  selected,
  (id) => {
    notice.value = ''
    if (id) {
      void detail.load()
    }
  },
  { immediate: true },
)
async function cancel(job: Job) {
  if (!active(job) || cancelling.value || !(await ask('确认取消任务 ' + job.taskId + '？'))) return
  const { signal } = cancelRequest.fresh()
  cancelling.value = true
  try {
    await governanceJson(path(job.taskId), session.runContext(signal), 'DELETE')
  } catch (e) {
    if (!signal.aborted && selected.value === job.taskId)
      notice.value = humanizeError(e) + ' 请核对最新状态。'
  } finally {
    if (!signal.aborted) {
      cancelling.value = false
      if (selected.value === job.taskId) void detail.load()
      void jobs.load()
    }
  }
}
async function retry(job: Job) {
  if (cancelling.value || !(await ask('按原始输入重新派发只读任务？将沿用原始输入，不重复发送回调。'))) return
  const { signal } = cancelRequest.fresh()
  cancelling.value = true
  try {
    const next = await governanceJson<Job>(path(job.taskId) + '/retry', session.runContext(signal), 'POST')
    if (signal.aborted || selected.value !== job.taskId) return
    await router.push({ query: { ...route.query, id: next.taskId } })
    if (!signal.aborted) void jobs.load()
  } catch (e) {
    if (!signal.aborted && selected.value === job.taskId) notice.value = humanizeError(e)
  } finally {
    cancelling.value = false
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
    <header class="line">
      <div>
        <h1>我的任务</h1>
        <p class="muted">当前账号的异步任务 · 北京时间</p>
      </div>
      <div class="row">
        <RouterLink to="/m/tasks">开发者工具</RouterLink>
        <button class="btn btn--ghost" :disabled="jobs.busy.value || cancelling" @click="refresh">
          刷新
        </button>
      </div>
    </header>
    <Drawer
      v-if="selected"
      title="任务详情"
      @close="router.replace({ query: { ...route.query, id: undefined } })"
    >
      <p v-if="notice" class="problem">{{ notice }}</p>
      <p v-if="detail.error.value" class="problem">{{ detail.error.value }}</p>
      <p v-else-if="detail.busy.value">加载中…</p>
      <div v-else-if="detail.data.value" class="stack">
        <div class="line">
          <strong>{{ taskName(detail.data.value.kind) }} · {{ selected }}</strong
          ><small>类型代码 {{ detail.data.value.kind }}</small>
          <span class="state" :data-status="detail.data.value.status">{{
            statuses[detail.data.value.status] || detail.data.value.status
          }}</span>
        </div>
        <p>
          创建于 {{ knowledgeDate(detail.data.value.createdAt) }} · 最后更新
          {{ knowledgeDate(detail.data.value.updatedAt) }}
        </p>
        <p v-if="detail.data.value.error" class="problem">失败原因 · {{ detail.data.value.error }}</p>
        <pre v-if="detail.data.value.result != null">{{
          typeof detail.data.value.result === 'string'
            ? detail.data.value.result
            : JSON.stringify(detail.data.value.result, null, 2)
        }}</pre>
        <div class="row">
          <RouterLink :to="{ path: '/m/tasks/async.stream', query: { taskId: selected } }"
            >查看事件流</RouterLink
          >
          <button
            v-if="
              detail.data.value.status === 'FAILED' && detail.data.value.kind.startsWith('agent.readonly.')
            "
            class="btn btn--primary"
            :disabled="cancelling"
            @click="retry(detail.data.value)"
          >
            重试只读任务
          </button>
          <button
            v-if="active(detail.data.value)"
            class="btn btn--danger"
            :disabled="cancelling"
            @click="cancel(detail.data.value)"
          >
            取消任务
          </button>
        </div>
      </div>
    </Drawer>
    <section class="box">
      <div class="row toolbar">
        <input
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
      <p v-if="jobs.error.value" class="problem">{{ jobs.error.value }}</p>
      <p v-else-if="!filtered.length" class="empty">
        {{ jobs.busy.value ? '正在加载…' : '没有符合条件的任务' }}
      </p>
      <template v-else>
        <div class="scroll" tabindex="0" aria-label="任务列表">
          <table class="actions">
            <thead>
              <tr>
                <th>任务类型</th>
                <th>任务 ID</th>
                <th>状态</th>
                <th>创建时间</th>
                <th>更新时间</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="t in filtered.slice((page - 1) * pageSize, page * pageSize)" :key="t.taskId">
                <td data-label="任务类型" :title="t.kind">{{ taskName(t.kind) }}</td>
                <td data-label="任务 ID">{{ t.taskId }}</td>
                <td data-label="状态">
                  <span class="state" :data-status="t.status">{{ statuses[t.status] || t.status }}</span>
                </td>
                <td data-label="创建时间">{{ knowledgeDate(t.createdAt) }}</td>
                <td data-label="更新时间">{{ knowledgeDate(t.updatedAt) }}</td>
                <td data-label="操作">
                  <RouterLink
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
