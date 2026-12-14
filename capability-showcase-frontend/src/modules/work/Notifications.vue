<script setup lang="ts">
import { onMounted, onUnmounted } from 'vue'
import { computed, ref } from 'vue'
import { useRead, listJobs, rows, statuses } from './read'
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
interface Flow {
  id: string
  finished: string
  outcome: string
  summary: string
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
          link: '/work/operations',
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
        link: '/work/operations',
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
          link: '/work/operations',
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
          link: '/work/readiness',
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
    for (const f of await rows<Flow>('/workflow/history', ctx))
      if (f.finished)
        items.push({
          id: 'flow:' + f.id,
          title:
            '申请已办结 · ' +
            (
              { granted: '通过', rejected: '驳回', timeout: '超时', auto: '自动受理' } as Record<
                string,
                string
              >
            )[f.outcome],
          summary: f.summary || f.id,
          link: '/work/history',
        })
  })
  await part('任务', async () => {
    for (const t of (await listJobs(ctx))
      .filter((t) => ['FAILED', 'SUCCEEDED', 'CANCELLED'].includes(t.status))
      .sort((a, b) => Date.parse(b.updatedAt) - Date.parse(a.updatedAt))
      .slice(0, 100)) {
      items.push({
        id: 'task:' + t.taskId + ':' + t.status,
        title: t.kind + ' · ' + statuses[t.status],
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
const unread = computed(() => data.value?.items.filter((n) => !isRead(n.id)) || [])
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
      <div class="line">
        <label><input type="checkbox" v-model="onlyUnread" /> 只看未读（{{ unread.length }}）</label
        ><button class="link" :disabled="saving || !unread.length" @click="mark(unread.map((v) => v.id))">
          本页全部已读
        </button>
      </div>
      <small
        >打开或刷新时汇总最近 100 项终态任务、50 项待办、最近 30 笔申请的结果和当日 80%
        请求配额提醒。已读标记保存 30 天。</small
      >
      <p class="problem" v-if="error || msg">{{ error || msg }}</p>
      <p class="problem" v-for="issue in data?.issues" :key="issue">{{ issue }}</p>
      <p v-if="busy">正在读取…</p>
      <p v-else-if="data && !(onlyUnread ? unread : data.items).length">当前没有匹配的通知</p>
      <article class="line divider" v-for="n in onlyUnread ? unread : data?.items" :key="n.id">
        <div>
          <RouterLink :to="n.link">{{ n.title }}</RouterLink>
          <p class="muted">{{ n.summary }}</p>
        </div>
        <span v-if="isRead(n.id)" class="muted">已读</span
        ><button v-else class="btn btn--ghost" :disabled="saving" @click="mark([n.id])">标为已读</button>
      </article>
    </section>
  </div>
</template>
