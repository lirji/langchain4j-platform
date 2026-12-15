<script setup lang="ts">
import { onMounted, onUnmounted, watch } from 'vue'
import { computed, ref } from 'vue'
import { type FlowRecord, outcomeText, recordLink } from './flowHistory'
import { usePagination, pageSize } from '../_shared/pagination'
import PageNav from '../_shared/PageNav.vue'
import { useRead, listJobs, rows, statuses, taskName } from './read'
import { inAlarm, type ModelHealth } from './alerts'
import { root } from './assets'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { useAbortable } from '../../composables/useAbortable'
import { knowledgeDate } from '../rag/knowledgePresentation'
const session = useSessionStore(),
  auth = useAuthStore(),
  request = useAbortable()
const onlyUnread = ref(false),
  marked = ref<string[]>([]),
  saving = ref(false),
  msg = ref('')
interface Notice {
  id: string
  title: string
  summary: string
  link: string
}
interface Approval {
  taskId: string
  summary: string
  name: string
}
interface Quota {
  tenantLimit: number
  tenantUsed: number
  userLimit: number
  userUsed: number
}
const { busy, error, data, load } = useRead(async (ctx) => {
  const items: Notice[] = [],
    issues: string[] = []
  async function part(name: string, get: () => Promise<void>) {
    try {
      await get()
    } catch (e) {
      issues.push(name + ' · ' + humanizeError(e))
    }
  }
  await part('配额', async () => {
    const q = await governanceJson<Quota>(root + '/quota', ctx)
    for (const [k, used, limit] of [
      ['个人', q.userUsed, q.userLimit],
      ['租户', q.tenantUsed, q.tenantLimit],
    ] as const) {
      if (limit > 0 && used >= limit * 0.8)
        items.push({
          id:
            'limit:' +
            k +
            ':' +
            knowledgeDate(Date.now()).split(' ')[0] +
            ':' +
            limit +
            ':' +
            (used >= limit),
          title: k + '请求额度' + (used >= limit ? '已用尽' : '即将用尽'),
          summary: used + ' / ' + limit,
          link: '/work/operations#quota',
        })
    }
  })
  const today = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date())
  await part('部门配额', async () => {
    const dept = await governanceJson<{ department: string; used: number; limit: number; admin: boolean }>(
      root + '/departments',
      ctx,
    )
    if (dept.limit > 0 && dept.used >= dept.limit * 0.8)
      items.push({
        id: 'dept:' + dept.department + ':' + today + ':' + dept.limit + ':' + (dept.used >= dept.limit),
        title: dept.used >= dept.limit ? '部门请求额度已用尽' : '部门请求额度即将用尽',
        summary: dept.department + ' · ' + dept.used + ' / ' + dept.limit,
        link: '/work/operations#department',
      })
    if (dept.admin) {
      const queue = await rows<{ mine: boolean; request: { id: string; department: string } }>(
        root + '/departments/pending',
        ctx,
      )
      const pending = queue.filter((v) => !v.mine)
      if (pending.length)
        items.push({
          id: 'review:' + pending.at(-1)!.request.id + ':' + pending.length,
          title: '部门预算待复核',
          summary: pending.length + ' 笔申请',
          link: '/work/operations#department',
        })
    }
  })
  if (session.credentialMode !== 'bearer' || auth.hasScope('role-admin') || auth.hasScope('usage.read')) {
    await part('模型告警', async () => {
      const models = await rows<ModelHealth>(root + '/summary?group=model&days=1', ctx)
      const alerts = models.filter(inAlarm).sort((a, b) => b.failures - a.failures)
      for (const m of alerts.slice(0, 10))
        items.push({
          id: 'model:' + today + ':' + m.label.slice(0, 256),
          title: '模型失败率告警',
          summary: m.label + ' · 近 24 小时 ' + m.calls + ' 次调用，' + m.failures + ' 次失败',
          link: '/work/readiness#models',
        })
    })
  }
  if (session.credentialMode !== 'bearer' || auth.hasScope('approve'))
    await part('待办', async () => {
      for (const t of (await rows<Approval>('/workflow/tasks', ctx)).slice(0, 50))
        items.push({
          id: 'approve:' + t.taskId,
          title: '审批待办 · ' + t.name,
          summary: t.summary,
          link: '/work/approvals?id=' + encodeURIComponent(t.taskId),
        })
    })
  await part('审批结果', async () => {
    for (const f of await rows<FlowRecord>('/workflow/history', ctx))
      if (f.finished)
        items.push({
          id: 'flow:' + f.id,
          title: '申请已办结 · ' + outcomeText(f),
          summary: f.summary || f.id,
          link: recordLink(f.id),
        })
  })
  await part('任务', async () => {
    for (const t of (await listJobs(ctx))
      .filter((t) => ['FAILED', 'SUCCEEDED', 'CANCELLED'].includes(t.status))
      .sort((a, b) => Date.parse(b.updatedAt) - Date.parse(a.updatedAt))
      .slice(0, 100)) {
      items.push({
        id: 'task:' + t.taskId + ':' + t.status,
        title: taskName(t.kind) + ' · ' + statuses[t.status],
        summary: knowledgeDate(t.updatedAt) + ' · ' + t.taskId,
        link: '/work/tasks?id=' + encodeURIComponent(t.taskId),
      })
    }
  })
  let read: string[] = []
  if (items.length)
    read = await governanceJson<string[]>(
      root + '/read',
      ctx,
      'POST',
      items.map((v) => v.id),
    )
  return { items, issues, read }
})
const isRead = (id: string) => marked.value.includes(id) || data.value?.read.includes(id)
const filters = ['全部', '需关注', '审批', '任务']
const category = ref('全部')
function attention(id: string) {
  return !id.startsWith('flow:') && (!id.startsWith('task:') || id.endsWith(':FAILED'))
}
function action(id: string) {
  switch (id.split(':')[0]) {
    case 'approve':
      return '处理审批'
    case 'review':
      return '复核预算'
    case 'model':
      return '检查模型'
    case 'flow':
      return '查看流程'
    case 'task':
      return '查看任务'
    default:
      return '查看配额'
  }
}
const selected = computed(() =>
  (data.value?.items || [])
    .filter(({ id }) => {
      switch (category.value) {
        case '需关注':
          return attention(id)
        case '审批':
          return /^(review|approve|flow):/.test(id)
        case '任务':
          return id.startsWith('task:')
        default:
          return true
      }
    })
    .sort((a, b) => Number(attention(b.id)) - Number(attention(a.id))),
)
const unread = computed(() => selected.value.filter((n) => !isRead(n.id)))
const visible = computed(() => (onlyUnread.value ? unread.value : selected.value))
const { items: pageItems, page, go } = usePagination(() => visible.value)
const pageUnread = computed(() => pageItems.value.filter((n) => !isRead(n.id)))
watch([onlyUnread, category], () => go(1))
async function mark(ids: string[]) {
  if (saving.value || !ids.length) return
  const { signal } = request.fresh()
  saving.value = true
  msg.value = ''
  try {
    const saved = await governanceJson<string[]>(
      root + '/read?mark=true',
      session.runContext(signal),
      'POST',
      ids,
    )
    if (!signal.aborted) marked.value.push(...saved)
  } catch (e) {
    if (!signal.aborted) msg.value = humanizeError(e)
  } finally {
    saving.value = false
  }
}
let timer: ReturnType<typeof setInterval>
function refreshVisible() {
  if (!document.hidden && !busy.value && !saving.value) void load()
}
onMounted(() => {
  timer = setInterval(refreshVisible, 60000)
  document.addEventListener('visibilitychange', refreshVisible)
})
onUnmounted(() => {
  clearInterval(timer)
  document.removeEventListener('visibilitychange', refreshVisible)
})
</script>
<template>
  <div class="work">
    <header class="line">
      <h1>通知中心</h1>
      <button class="btn btn--ghost" :disabled="busy || saving" @click="load">刷新</button
      ><small>页面可见时每分钟更新</small>
    </header>
    <section class="box stack">
      <nav class="filters" aria-label="通知分类">
        <button v-for="f in filters" :key="f" :aria-pressed="category === f" @click="category = f">
          {{ f }}
        </button>
      </nav>
      <div class="line">
        <label><input type="checkbox" v-model="onlyUnread" /> 只看未读（{{ unread.length }}）</label
        ><button
          class="link"
          :disabled="saving || !pageUnread.length"
          @click="mark(pageUnread.map((v) => v.id))"
        >
          {{ category === '全部' || visible.length > pageSize ? '本页全部已读' : '本类全部已读' }}
        </button>
      </div>
      <details>
        <summary>哪些通知需要关注？</summary>
        <p>
          待审批、预算复核、失败任务、模型告警和用量达到 80% 的配额提醒优先展示。标为已读不会处理对应事项。
        </p>
        <small>汇总最近 100 项已结束任务、50 项待办及最近 30 笔申请的结果。已读标记保存 30 天。</small>
      </details>
      <p class="problem" v-if="error || msg">{{ error || msg }}</p>
      <p class="problem" v-for="issue in data?.issues" :key="issue">{{ issue }}</p>
      <p v-if="busy">正在读取…</p>
      <p v-else-if="data && !visible.length">当前没有匹配的通知</p>
      <article class="line divider" v-for="n in pageItems" :key="n.id">
        <div class="notice">
          <b :class="{ muted: isRead(n.id) }"
            ><span v-if="attention(n.id)" class="priority">需关注</span>{{ n.title }}</b
          >
          <p class="muted">{{ n.summary }}</p>
        </div>
        <div class="row">
          <RouterLink :to="n.link">{{ action(n.id) }} →</RouterLink
          ><span v-if="isRead(n.id)" class="muted">已读</span
          ><button v-else class="btn btn--ghost" :disabled="saving" @click="mark([n.id])">标为已读</button>
        </div>
      </article>
      <PageNav label="通知" :page="page" :count="visible.length" @change="go" />
    </section>
  </div>
</template>

<style scoped>
.filters {
  display: flex;
  gap: 4px;
  border-bottom: 1px solid var(--border);
}
.filters button {
  color: var(--text-muted);
  background: none;
  border: 0;
  padding: 10px;
  cursor: pointer;
  font: inherit;
  border-bottom: 2px solid transparent;
}
.filters [aria-pressed='true'] {
  color: var(--primary);
  border-color: currentColor;
  font-weight: 600;
}
details {
  font-size: 13px;
  color: var(--text-muted);
}
summary {
  cursor: pointer;
}
.notice {
  overflow-wrap: anywhere;
  flex: 1 1 300px;
  min-width: 0;
}
.priority {
  font-size: 12px;
  color: var(--primary);
  background: var(--primary-soft);
  padding: 3px 6px;
  margin-right: 8px;
  border-radius: 4px;
}
</style>
