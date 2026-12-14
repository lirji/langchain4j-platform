<script setup lang="ts">
import { computed } from 'vue'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { listDocumentsPaged } from '../../api/knowledge'
import { listJobs, rows, statuses, active, useRead } from './read'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { RouterLink } from 'vue-router'

const auth = useAuthStore()
const session = useSessionStore()
const bearer = session.credentialMode === 'bearer'
const canApprove = !bearer || auth.hasScope('approve')
const jobs = useRead(listJobs)
const inbox = useRead(
  (ctx) => rows<{ taskId: string; name: string; summary?: string }>('/workflow/tasks', ctx),
  canApprove,
)
const docs = useRead(async (ctx) => {
  const result = await listDocumentsPaged('tenant', 1, 10, ctx)
  if (!Number.isInteger(result?.total)) throw new Error('未获取文档总数')
  return result.total
})
const cards = computed(() => [
  {
    label: '租户文档',
    value: docs.data.value,
    source: docs,
    to: '/m/rag/rag.documents.list',
    color: 'var(--primary)',
  },
  {
    label: '审批待办',
    value: inbox.data.value?.length,
    source: inbox,
    to: '/work/approvals',
    denied: !canApprove,
    color: '#8b5cf6',
  },
  {
    label: '进行中任务',
    value: jobs.data.value?.filter(active).length,
    source: jobs,
    to: '/work/tasks?status=active',
    color: '#0d9488',
  },
  {
    label: '失败任务',
    value: jobs.data.value?.filter((t) => t.status === 'FAILED').length,
    source: jobs,
    to: '/work/tasks?status=FAILED',
    color: '#dc6b37',
  },
])
const recent = computed(() =>
  [...(jobs.data.value ?? [])].sort((a, b) => Date.parse(b.updatedAt) - Date.parse(a.updatedAt)).slice(0, 5),
)
function refresh() {
  void docs.load()
  void jobs.load()
  if (canApprove) void inbox.load()
}
const shortcuts = [
  ['接入与运行检查', '/work/readiness'],
  ['智能对话', '/m/chat'],
  ['上传文档', '/m/rag/rag.upload.file'],
  ['知识检索', '/m/rag/rag.query'],
  ['我的智能体', '/work/agents'],
  ['数据问答', '/m/analytics'],
  ['申请退款', '/m/workflow/workflow.refund.start'],
]
</script>
<template>
  <div class="work">
    <header class="line">
      <div>
        <h1>工作台</h1>
        <p class="muted">
          {{
            bearer
              ? auth.user?.tenant + ' · ' + auth.username
              : session.hasCredential
                ? '当前 API Key'
                : '登录后查看业务数据'
          }}
        </p>
      </div>
      <div class="row">
        <button class="btn btn--ghost" :disabled="cards.some((c) => c.source.busy.value)" @click="refresh">
          刷新
        </button>
        <RouterLink class="btn btn--primary upload" to="/m/rag/rag.upload.file">＋ 上传文档</RouterLink>
      </div>
    </header>
    <div class="metrics">
      <div v-for="c in cards" :key="c.label" class="box metric" :style="{ '--accent': c.color }">
        <div class="line">
          <span>{{ c.label }}</span
          ><span aria-hidden="true">↗</span>
        </div>
        <RouterLink :to="c.to" :aria-label="c.label + '，查看详情'">
          <strong v-if="c.value != null">{{ c.value.toLocaleString() }}</strong>
          <span v-else>{{ c.denied ? '需审批权限' : c.source.busy.value ? '加载中…' : '暂不可用' }}</span>
        </RouterLink>
        <small v-if="c.source.error.value">{{ c.source.error.value }}</small>
      </div>
    </div>
    <nav class="box row quick" aria-label="常用操作">
      <h2>常用操作</h2>
      <RouterLink v-for="[label, to] in shortcuts" :key="to" :to="to">{{ label }}</RouterLink>
    </nav>
    <div class="panes">
      <section class="box">
        <div class="line">
          <h2>我的任务</h2>
          <RouterLink to="/work/tasks">查看全部 →</RouterLink>
        </div>
        <div v-if="recent.length" class="stack">
          <div v-for="job in recent" :key="job.taskId" class="line divider">
            <div>
              <RouterLink :to="{ path: '/work/tasks', query: { id: job.taskId } }">{{
                job.kind || job.taskId
              }}</RouterLink>
              <p class="muted">{{ knowledgeDate(job.updatedAt) }} · 北京时间</p>
            </div>
            <span class="state" :data-status="job.status">{{ statuses[job.status] || job.status }}</span>
          </div>
        </div>
        <p v-else class="empty">{{ jobs.error.value || (jobs.busy.value ? '正在加载任务…' : '暂无任务') }}</p>
      </section>
      <section class="box">
        <div class="line">
          <h2>审批待办</h2>
          <RouterLink v-if="canApprove" to="/work/approvals">去处理 →</RouterLink>
        </div>
        <div v-if="inbox.data.value?.length" class="stack">
          <div v-for="t in inbox.data.value.slice(0, 5)" :key="t.taskId" class="divider">
            <RouterLink :to="{ path: '/work/approvals', query: { id: t.taskId } }">{{
              t.name || t.taskId
            }}</RouterLink>
            <p class="muted">{{ t.summary || t.taskId }}</p>
          </div>
        </div>
        <p v-else class="empty">
          {{
            !canApprove
              ? '当前账号无审批权限'
              : inbox.error.value || (inbox.busy.value ? '正在加载待办…' : '暂无审批待办')
          }}
        </p>
      </section>
    </div>
  </div>
</template>
<style scoped>
.metrics,
.panes {
  display: grid;
  gap: 16px;
  grid-template-columns: repeat(4, minmax(0, 1fr));
}
.panes {
  grid-template-columns: 1.35fr 1fr;
}
.metric {
  position: relative;
  display: grid;
  align-content: start;
  gap: 10px;
}
.metric .line span:first-child {
  border-left: 3px solid var(--accent);
  padding-left: 9px;
  font-weight: 550;
}
.metric strong {
  font-size: 30px;
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
  color: var(--text);
}
.metric a::after {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: 14px;
}
.metric a:hover::after {
  box-shadow: inset 0 0 0 1px var(--accent);
}
.work a.upload {
  color: var(--primary-fg);
}
.quick h2 {
  margin-right: 10px;
}
.quick a {
  background: var(--primary-soft);
  border-radius: 8px;
  padding: 7px 12px;
}
@media (max-width: 960px) {
  .metrics {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 8px;
  }
  .panes {
    display: block;
  }
  .metric:nth-child(n + 3) {
    margin-top: 0;
  }
}
</style>
