<script setup lang="ts">
import Icon from '../../components/layout/navigation/NavModuleIcon.vue'
import { computed, ref } from 'vue'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { listDocumentsPaged } from '../../api/knowledge'
import { listJobs, rows, statuses, taskName, active, useRead } from './read'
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

const counts = computed(() => {
  const all = jobs.data.value
  if (!all) return
  const running = all.filter(active).length
  const failed = all.filter((j) => j.status === 'FAILED').length
  const done = all.filter((j) => j.status === 'SUCCEEDED').length
  return { running, failed, done, other: all.length - running - failed - done }
})
const cards = computed(() => [
  {
    label: '租户待审批',
    value: inbox.data.value?.length,
    source: inbox,
    denied: !canApprove,
    to: '/work/approvals',
    icon: 'review',
    tone: 'violet',
  },
  {
    label: '进行中任务',
    value: counts.value?.running,
    source: jobs,
    to: '/work/tasks?status=active',
    icon: 'clock',
    tone: 'blue',
  },
  {
    label: '失败任务',
    value: counts.value?.failed,
    source: jobs,
    to: '/work/tasks?status=FAILED',
    icon: 'warning',
    tone: 'red',
  },
  {
    label: '租户文档',
    value: docs.data.value,
    source: docs,
    to: '/m/rag/rag.documents.list',
    icon: 'rag',
    tone: 'green',
  },
])
const tab = ref('最近任务')
const recent = computed(() =>
  [...(jobs.data.value || [])]
    .filter((j) => (tab.value === '进行中' ? active(j) : tab.value !== '失败任务' || j.status === 'FAILED'))
    .sort((a, b) => Date.parse(b.updatedAt) - Date.parse(a.updatedAt))
    .slice(0, 5),
)
const breakdown = computed(() => {
  const c = counts.value
  if (!c) return []
  return [
    { label: '已完成', value: c.done, tone: 'green', path: '/work/tasks?status=SUCCEEDED' },
    { label: '进行中', value: c.running, tone: 'blue', path: '/work/tasks?status=active' },
    { label: '失败', value: c.failed, tone: 'red', path: '/work/tasks?status=FAILED' },
    { label: '其他', value: c.other, tone: 'gray', path: '/work/tasks' },
  ].filter((v) => v.value)
})
const shortcuts = [
  ['chat', '智能对话', '/m/chat'],
  ['search', '知识检索', '/m/rag/rag.query'],
  ['agent', '我的智能体', '/work/agents'],
  ['analytics', '数据问答', '/m/analytics'],
  ['refund', '申请退款', '/m/workflow/workflow.refund.start'],
  ['pulse', '运行检查', '/work/readiness'],
  ['bell', '通知中心', '/work/notifications'],
]
function refresh() {
  void docs.load()
  void jobs.load()
  if (canApprove) void inbox.load()
}
</script>
<template>
  <div class="work desk">
    <header class="line">
      <div>
        <h1>工作台</h1>
        <p class="muted">
          {{
            bearer
              ? auth.user?.tenant + ' · ' + auth.username
              : session.hasCredential
                ? '当前使用 API Key 访问'
                : '请先登录查看工作数据'
          }}
        </p>
      </div>
      <div class="row">
        <button class="btn btn--ghost" :disabled="cards.some((c) => c.source.busy.value)" @click="refresh">
          <Icon name="refresh" />刷新
        </button>
        <RouterLink class="btn btn--primary upload" to="/m/rag/rag.upload.file"
          ><Icon name="upload" />上传文档</RouterLink
        >
      </div>
    </header>
    <template v-if="session.hasCredential">
      <section class="tiles" aria-label="工作概览">
        <div v-for="c in cards" :key="c.label" class="box tile" :data-tone="c.tone">
          <div>
            <span>{{ c.label }}</span>
            <RouterLink
              v-if="c.value != null"
              :to="c.to"
              :aria-label="c.label + ' ' + c.value + '，查看详情'"
              >{{ c.value.toLocaleString() }}</RouterLink
            >
            <small v-else-if="c.denied">无审批权限</small>
            <small v-else-if="c.source.busy.value">加载中…</small>
            <button v-else class="link" @click="c.source.load">重新加载</button>
          </div>
          <span class="symbol"><Icon :name="c.icon" /></span>
        </div>
      </section>
      <p v-if="docs.error.value" class="problem">文档数量未加载 · {{ docs.error.value }}</p>
    </template>
    <div class="panes" v-if="session.hasCredential">
      <section class="box queue">
        <div class="line">
          <h2>我的任务 <small>最近更新 · 最多 5 项</small></h2>
          <RouterLink to="/work/tasks">全部任务 →</RouterLink>
        </div>
        <div class="tabs">
          <button
            v-for="t in ['最近任务', '失败任务', '进行中']"
            :key="t"
            :aria-pressed="tab === t"
            @click="tab = t"
          >
            {{ t }}
          </button>
        </div>
        <p v-if="jobs.error.value" class="problem">{{ jobs.error.value }}</p>
        <div v-else-if="recent.length" class="scroll" tabindex="0" role="region" aria-label="任务记录">
          <table class="actions">
            <thead>
              <tr>
                <th>任务类型</th>
                <th>任务 ID</th>
                <th>状态</th>
                <th>更新于（北京时间）</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="job in recent" :key="job.taskId">
                <td data-label="任务类型">{{ taskName(job.kind) }}</td>
                <td data-label="任务 ID">{{ job.taskId }}</td>
                <td data-label="状态">
                  <span class="state" :data-status="job.status">{{
                    statuses[job.status] || job.status
                  }}</span>
                </td>
                <td data-label="更新于（北京时间）">{{ knowledgeDate(job.updatedAt) }}</td>
                <td data-label="操作">
                  <RouterLink
                    :to="{ path: '/work/tasks', query: { id: job.taskId } }"
                    :aria-label="'查看任务 ' + job.taskId"
                    >{{ job.status === 'FAILED' ? '查原因' : '详情' }}</RouterLink
                  >
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else class="empty">
          {{
            jobs.busy.value
              ? '正在加载任务…'
              : tab === '失败任务'
                ? '当前列表没有失败任务'
                : tab === '进行中'
                  ? '当前没有进行中的任务'
                  : '暂无任务'
          }}
        </p>
      </section>
      <aside>
        <section class="box approvals" v-if="canApprove">
          <div class="line">
            <h2>租户审批待办</h2>
            <RouterLink to="/work/approvals">全部待办 →</RouterLink>
          </div>
          <div
            v-if="inbox.data.value?.length"
            class="scroll"
            tabindex="0"
            role="region"
            aria-label="审批列表"
          >
            <table class="actions">
              <thead>
                <tr>
                  <th>事项</th>
                  <th>摘要</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="t in inbox.data.value.slice(0, 5)" :key="t.taskId">
                  <td data-label="事项">{{ t.name || '审批' }}</td>
                  <td data-label="摘要">{{ t.summary || t.taskId }}</td>
                  <td data-label="操作">
                    <RouterLink
                      :to="{ path: '/work/approvals', query: { id: t.taskId } }"
                      :aria-label="'处理审批 ' + t.taskId"
                      >处理</RouterLink
                    >
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else :class="inbox.error.value ? 'problem' : 'empty'">
            {{ inbox.error.value || (inbox.busy.value ? '正在加载待办…' : '租户暂无待审批事项') }}
          </p>
        </section>
        <section v-if="breakdown.length" class="box distribution">
          <div class="line">
            <h2>任务分布</h2>
            <small>最近 {{ jobs.data.value?.length }} 项</small>
          </div>
          <div class="bar" aria-hidden="true">
            <span v-for="b in breakdown" :key="b.label" :data-tone="b.tone" :style="{ flex: b.value }" />
          </div>
          <div class="legend">
            <RouterLink v-for="b in breakdown" :key="b.label" :data-tone="b.tone" :to="b.path"
              >{{ b.label }} <b>{{ b.value }}</b></RouterLink
            >
          </div>
        </section>
        <section class="box" v-if="!canApprove || (!breakdown.length && !inbox.data.value?.length)">
          <h2>开始使用</h2>
          <p class="muted">上传文档后，可在知识库管理中检查检索结果。</p>
          <RouterLink to="/work/libraries">查看知识库 →</RouterLink>
        </section>
      </aside>
    </div>
    <nav class="box shortcuts" aria-label="常用操作">
      <h2>常用操作</h2>
      <RouterLink v-for="[icon, label, to] in shortcuts" :key="to" :to="to"
        ><Icon :name="icon" />{{ label }}</RouterLink
      >
    </nav>
  </div>
</template>
<style scoped>
.desk {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 18px;
  container-type: inline-size;
}
.desk .box {
  margin: 0;
  border-radius: 13px;
  box-shadow: 0 2px 5px #20356305;
}
.desk .btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
}
.desk .upload {
  color: var(--primary-fg);
}
.tiles,
.panes {
  display: grid;
  gap: 16px;
  grid-template-columns: repeat(4, minmax(0, 1fr));
}
[data-tone='violet'] {
  --tone: #8764dc;
}
[data-tone='blue'] {
  --tone: var(--primary);
}
[data-tone='green'] {
  --tone: #14a184;
}
[data-tone='red'] {
  --tone: #e66a48;
}
[data-tone='gray'] {
  --tone: var(--text-muted);
}
.desk .tile {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  padding: 16px 19px;
  color: var(--text-muted);
  font-weight: 550;
}
.tile a,
.tile small,
.tile button {
  display: block;
  margin-top: 4px;
}
.tile a {
  font-size: 30px;
  font-weight: 700;
  color: var(--text);
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
}
.tile a:after {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: 13px;
}
.tile a:hover:after,
.tile a:focus-visible:after {
  box-shadow: inset 0 0 0 2px var(--tone);
}
.symbol {
  display: grid;
  place-items: center;
  width: 42px;
  height: 42px;
  border-radius: 13px;
  background: color-mix(in srgb, var(--tone) 11%, transparent);
  color: var(--tone);
  flex: none;
}
.symbol svg {
  width: 24px;
  height: 24px;
}
.desk .shortcuts {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 14px 18px;
}
.shortcuts h2 {
  font-size: 15px;
}
.shortcuts a {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 3px;
  color: var(--text);
  font-weight: 500;
  border-radius: 6px;
}
.shortcuts svg {
  color: var(--primary);
  width: 18px;
  height: 18px;
}
.shortcuts a:hover {
  color: var(--primary);
  background: var(--primary-soft);
}
.panes {
  grid-template-columns: minmax(0, 1fr);
  align-items: start;
}
.panes aside {
  min-width: 0;
  display: grid;
  gap: 16px;
}
.panes .line a {
  font-size: 13px;
}
.tabs {
  display: flex;
  gap: 20px;
  margin-top: 12px;
  border-bottom: 1px solid var(--border);
}
.tabs button {
  padding: 7px 0;
  border: 0;
  color: var(--text-muted);
  background: none;
  border-bottom: 2px solid transparent;
  font-weight: 550;
}
.tabs button[aria-pressed='true'] {
  color: var(--primary);
  border-color: currentColor;
}
.desk .scroll {
  margin-top: 12px;
}
.desk :is(td, th) {
  font-size: 13px;
  padding: 11px 8px;
  min-width: 68px;
}
.queue :is(td, th) {
  white-space: nowrap;
}
.approvals tr > :nth-child(2) {
  min-width: 124px;
}
.bar {
  display: flex;
  gap: 3px;
  height: 10px;
  border-radius: 8px;
  overflow: hidden;
  margin: 18px 0 12px;
}
.bar span {
  background: var(--tone);
}
.legend {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
}
.legend a {
  font-size: 13px;
  color: var(--text-muted);
  font-weight: 400;
}
.legend b {
  color: var(--text);
}
.legend a:before {
  content: '';
  display: inline-block;
  width: 8px;
  height: 8px;
  margin-right: 5px;
  border-radius: 50%;
  background: var(--tone);
}
@container (max-width:850px) {
  .panes {
    grid-template-columns: minmax(0, 1fr);
  }
  .desk .shortcuts {
    display: grid;
    grid-template-columns: repeat(4, 1fr);
  }
  .desk .tile {
    padding: 12px;
  }
  .symbol {
    width: 34px;
    height: 34px;
  }
}
@container (max-width:680px) {
  .tiles {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px;
  }
  .desk .shortcuts {
    grid-template-columns: repeat(3, 1fr);
  }
  .shortcuts h2 {
    grid-column: 1/-1;
  }
  .tile a {
    font-size: 24px;
  }
  .desk .shortcuts a {
    font-size: 13px;
  }
  .panes aside {
    grid-row: auto;
  }
}
@container (max-width:340px) {
  .desk .shortcuts {
    grid-template-columns: repeat(2, 1fr);
  }
  .symbol {
    display: none;
  }
}
</style>
