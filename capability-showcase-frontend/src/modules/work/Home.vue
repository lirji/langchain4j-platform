<script setup lang="ts">
import Ridge from '../../components/common/Ridge.vue'
import Icon from '../../components/layout/navigation/NavModuleIcon.vue'
import { computed, ref, watch } from 'vue'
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
import { useWorkspacePermissions } from './permissions'
const { available: menus, can } = useWorkspacePermissions()
import { usePreferences, toggle } from './preferences'
import Personalize from './Personalize.vue'
import { useFeed, useNoticeUpdates } from './feed'
import { listApprovals } from './approvalInbox'
import { root } from './assets'
import { type Summary, valueText } from './report'
const prefs = usePreferences(),
  settings = ref(false)
const feed = useFeed()
const alerts = computed(
  () => feed.data.value?.items.filter((n) => feed.attention(n.id) && !n.id.startsWith('approve:')) ?? [],
)
const operator = !bearer || auth.hasScope('usage.read') || auth.hasScope('role-admin')
const trend = useRead((ctx) => rows<Summary>(root + '/summary?group=date&days=7', ctx), operator)
const today = computed(() =>
  trend.data.value?.find(
    (r) => r.label === new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date()),
  ),
)
const comparison = computed(() => {
  const day = (delta: number) =>
    new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(
      new Date(Date.now() - delta * 86400000),
    )
  const [latest, prior] = [1, 2].map((n) => trend.data.value?.find((r) => r.label === day(n)))
  if (!latest || !prior?.calls) return ''
  const change = ((latest.calls - prior.calls) * 100) / prior.calls
  return '昨日调用较前日 ' + (change > 0 ? '+' : '') + change.toFixed(1) + '%'
})
const peak = computed(() => Math.max(1, ...(trend.data.value ?? []).map((r) => r.calls)))
const guide = computed(() =>
  [
    ['检查模型可用性', '/work/readiness'],
    ['上传知识文档', '/m/rag/rag.upload.file', 'ingest'],
    ['创建智能体', '/work/studio', 'agent'],
    ['完成首次调试', '/work/studio', 'agent'],
    ['发布应用', '/work/applications', 'agent'],
  ].filter(([, , scope]) => !scope || can(scope)),
)
const jobs = useRead(listJobs)
const inbox = useRead(listApprovals, canApprove)
const notices = useNoticeUpdates()
watch(jobs.data, value => { if (value) notices?.jobs(value) })
watch(inbox.data, value => { if (value) notices?.approvals(value) })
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
const baseCards = computed(() => [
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
const cards = computed(() => {
  const available = baseCards.value.filter((c) => !c.denied)
  if (!operator || !today.value) return available
  const r = today.value
  return [
    ...available.filter((c) => c.tone === 'violet' || c.tone === 'red' || (!canApprove && c.tone === 'blue')),
    {
      label: '今日模型调用',
      value: r.calls,
      source: trend,
      to: '/work/operations',
      icon: 'pulse',
      tone: 'blue',
      denied: false,
    },
    {
      label: '今日估算 · USD',
      value: valueText(r, 'usd'),
      source: trend,
      to: can('usage.read') ? '/work/usage' : '/work/operations',
      icon: 'analytics',
      tone: 'green',
      denied: false,
    },
  ]
})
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
function links(paths: string[]) {
  return paths.flatMap((path) =>
    menus.value.filter((m) => m.path === path).map((m) => [m.icon, m.label, m.path]),
  )
}
const starters = [
  ['agent', '配置智能体', '选择模型，连接知识库和工具，在发布前调试。', '/work/studio', 'agent'],
  ['rag', '管理知识库', '整理团队文档，查看入库进度与检索效果。', '/work/libraries'],
  ['interop-eval', '开发者中心', '按模块查找接口，核对调用条件与权限。', '/developer'],
]
const shortcutIcons: Record<string, string> = {
  '/m/chat': 'chat',
  '/m/analytics': 'analytics',
  '/work/notifications': 'bell',
  '/work/readiness': 'pulse',
  '/work/tasks': 'tasks',
  '/m/workflow/workflow.refund.start': 'workflow',
}
import { useBreakpoint } from '../../composables/useBreakpoint'
const { isPhone } = useBreakpoint()
const allShortcuts = ref(false)
const shortcuts = computed(() => links(prefs.pins))
const shownShortcuts = computed(() => isPhone.value && !allShortcuts.value ? shortcuts.value.slice(0, 4) : shortcuts.value)
function refresh() {
  if (operator) void trend.load()
  if (!feed.saving.value) void feed.load()
  void docs.load()
  void jobs.load()
  if (canApprove) void inbox.load()
}
</script>
<template>
  <div class="work desk" :class="{ connected: session.hasCredential }">
    <header class="work-horizon">
      <Ridge />
      <div class="horizon-copy">
        <span class="workspace-kicker">AI WORKSPACE</span>
        <h1>工作台</h1>
        <p v-if="bearer">{{ auth.user?.tenant }} · {{ auth.username }}</p>
        <p v-else-if="session.hasCredential">当前使用 API Key 访问</p>
        <p v-else>登录后查看任务进度、审批待办和团队文档。</p>
        <div class="row">
          <RouterLink v-if="!session.hasCredential" class="btn launch" to="/login">登录工作台 →</RouterLink>
          <RouterLink v-else class="btn launch" to="/m/chat"><Icon name="chat" />智能对话</RouterLink>
          <RouterLink v-if="can('ingest')" class="btn upload" to="/m/rag/rag.upload.file"
            ><Icon name="upload" />上传文档</RouterLink
          >
        </div>
      </div>
      <button
        v-if="session.hasCredential"
        class="btn sync"
        :disabled="cards.some((c) => c.source.busy.value)"
        @click="refresh"
      >
        <Icon name="refresh" />刷新
      </button>
    </header>
    <Personalize v-if="settings" @close="settings = false" />
    <template v-if="session.hasCredential">
      <section class="tiles" aria-label="工作概览">
        <div
          v-for="c in cards"
          :key="c.label"
          class="box tile"
          :class="{ actionable: c.value != null }"
          :data-tone="c.tone"
        >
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
            <button v-else class="link" :aria-label="'重新加载' + c.label" @click="c.source.load">重新加载</button>
          </div>
          <span class="symbol" aria-hidden="true"><Icon :name="c.icon" /></span>
        </div>
      </section>
      <div class="alert-strip" v-if="alerts.length">
        <RouterLink to="/work/notifications?view=attention">需关注 {{ alerts.length }} 项</RouterLink>
        <RouterLink :to="alerts[0].link">{{ alerts[0].title }} →</RouterLink>
      </div>
      <p v-if="docs.error.value" class="problem">文档数量未加载 · {{ docs.error.value }}</p>
    </template>
    <section class="launchpad">
      <div class="line">
        <h2>常用操作</h2>
        <button v-if="isPhone && shortcuts.length > 4" class="link" :aria-expanded="allShortcuts"
          aria-controls="home-shortcuts" @click="allShortcuts = !allShortcuts">
          {{ allShortcuts ? '收起操作' : '全部操作（' + shortcuts.length + '）' }}
        </button>
        <button class="link" @click="settings = true">偏好设置</button>
      </div>
      <nav v-if="shortcuts.length" id="home-shortcuts" aria-label="常用操作">
        <RouterLink v-for="[icon, label, to] in shownShortcuts" :key="to" :to="to">
          <Icon :name="shortcutIcons[to] ?? icon" />{{ label }}
        </RouterLink>
      </nav>
      <p v-else class="muted">在偏好设置中选择常用入口，或点击侧栏菜单旁的星标。</p>
    </section>
    <section class="workspace-start" v-if="!session.hasCredential" aria-label="探索工作台">
      <RouterLink v-for="[icon, title, summary, to] in starters" :key="to" class="box" :to="to">
        <Icon :name="icon" />
        <h2>{{ title }} <span aria-hidden="true">↗</span></h2>
        <p class="muted">{{ summary }}</p>
      </RouterLink>
    </section>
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
        <p v-if="jobs.error.value" class="problem" role="alert">
          {{ jobs.error.value }} <button class="link" @click="jobs.load">重试任务列表</button>
        </p>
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
                    :aria-label="(job.status === 'FAILED' ? '查原因' : '详情') + ' · 任务 ' + job.taskId"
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
          <p v-else-if="inbox.error.value" class="problem" role="alert">
            {{ inbox.error.value }} <button class="link" @click="inbox.load">重试审批待办</button>
          </p>
          <p v-else class="empty" role="status">
            {{ inbox.busy.value ? '正在加载待办…' : '租户暂无待审批事项' }}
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
        <section class="box" v-if="jobs.data.value?.length === 0 && (!canApprove || inbox.data.value?.length === 0)">
          <h2>开始使用</h2>
          <p class="muted">{{ can('ingest') ? '上传文档后，可在知识库管理中检查检索结果。' : '在知识库中查看共享给你的文档集合。' }}</p>
          <RouterLink to="/work/libraries">查看知识库 →</RouterLink>
        </section>
      </aside>
    </div>
    <nav v-if="prefs.recent.length" class="box row">
      <h2>最近访问</h2>
      <RouterLink v-for="[, label, to] in links(prefs.recent)" :key="to" :to="to">{{ label }}</RouterLink>
    </nav>
    <section v-if="operator && session.hasCredential" class="box stack">
      <div class="line">
        <h2>近 7 天模型调用</h2>
        <RouterLink to="/work/operations">运营分析 →</RouterLink>
      </div>
      <p v-if="trend.busy.value" class="skeleton">正在汇总…</p>
      <p v-else-if="trend.error.value" class="problem" role="alert">
        {{ trend.error.value }} <button class="link" @click="trend.load">重试调用统计</button>
      </p>
      <p v-else-if="!trend.data.value?.length" class="muted">暂无可见调用，完成一次对话后可回来查看。</p>
      <template v-else
        ><strong v-if="comparison">{{ comparison }}</strong
        ><small
          >北京时间 · 按实际有调用的日期展示，首末日可能不完整。费用仅汇总已计价调用，不能用于结算。</small
        >
        <div v-for="r in trend.data.value" :key="r.label" class="trend">
          <span>{{ r.label }}</span
          ><i :style="{ width: (100 * r.calls) / peak + '%' }" /><strong>{{ r.calls }}</strong
          ><small>{{ r.failures }} 失败</small>
        </div></template
      >
    </section>
    <details
      v-if="prefs.guide && session.hasCredential"
      class="box"
      :open="docs.data.value === 0 && !jobs.data.value?.length"
    >
      <summary>
        快速上手 · 手动记录 {{ guide.filter(([name]) => prefs.steps.includes(name)).length }} /
        {{ guide.length }}
      </summary>
      <div class="stack">
        <div v-for="[label, path] in guide" :key="label" class="line divider">
          <label
            ><input
              type="checkbox"
              :checked="prefs.steps.includes(label)"
              @change="toggle(prefs.steps, label)"
            />
            {{ label }}</label
          ><RouterLink :to="path">前往 →</RouterLink>
        </div>
        <button class="link" @click="prefs.guide = false">隐藏引导</button>
      </div>
    </details>
  </div>
</template>
<style scoped>
.alert-strip {
  display: flex;
  align-items: center;
  gap: var(--work-group-gap);
  background: var(--primary-soft);
  padding: var(--unit-10) var(--space-4);
  border-radius: var(--radius);
  font-size: var(--fs-sm);
}
.alert-strip a:last-child {
  white-space: nowrap;
  text-overflow: ellipsis;
  overflow: hidden;
}
.alert-strip a:first-child {
  flex-shrink: 0;
}
.trend {
  display: grid;
  align-items: center;
  grid-template-columns: var(--label-short) minmax(0, 1fr) auto auto;
  gap: var(--unit-10);
  font-size: var(--fs-sm);
  font-variant-numeric: tabular-nums;
}
.trend i {
  background: var(--primary);
  height: var(--unit-10);
  border-radius: var(--radius-sm);
}

.desk {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--unit-20);
  container-type: inline-size;
}
.desk .box {
  margin: 0;
  border-radius: var(--radius-lg);
  box-shadow: 0 2px 5px #20356305;
}
.desk .btn {
  display: inline-flex;
  align-items: center;
  gap: var(--work-gap);
}
.tiles,
.panes {
  display: grid;
  gap: var(--space-4);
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
  gap: var(--space-1);
  padding: var(--space-4) var(--unit-20);
  color: var(--text-muted);
  font-weight: 550;
}
.tile a,
.tile small,
.tile button {
  display: block;
  margin-top: var(--space-1);
}
.tile a {
  font-size: clamp(var(--type-subtitle), 2vw, var(--fs-2xl));
  font-weight: 700;
  color: var(--text);
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
}
.tile a:after {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: var(--radius-lg);
}
.tile a:hover:after,
.tile a:focus-visible:after {
  box-shadow: inset 0 0 0 2px var(--tone);
}
.symbol {
  display: grid;
  place-items: center;
  width: var(--unit-40);
  height: var(--unit-40);
  border-radius: var(--radius-lg);
  background: color-mix(in srgb, var(--tone) 11%, transparent);
  color: var(--tone);
  flex: none;
}
.symbol svg {
  width: var(--space-5);
  height: var(--space-5);
}
.panes {
  grid-template-columns: minmax(0, 1fr);
  align-items: start;
}
.panes aside {
  min-width: 0;
  display: grid;
  gap: var(--space-4);
}
.panes .line a {
  font-size: var(--fs-sm);
}
.tabs {
  display: flex;
  gap: var(--unit-20);
  margin-top: var(--work-group-gap);
  border-bottom: 1px solid var(--border);
}
.tabs button {
  padding: var(--work-gap) 0;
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
  margin-top: var(--work-group-gap);
}
.desk :is(td, th) {
  font-size: var(--fs-sm);
  padding: var(--work-group-gap) var(--work-gap);
  min-width: var(--column-compact);
}
.queue :is(td, th) {
  white-space: nowrap;
}
.approvals tr > :nth-child(2) {
  min-width: var(--field-short);
}
.bar {
  display: flex;
  gap: var(--space-1);
  height: var(--unit-10);
  border-radius: var(--radius);
  overflow: hidden;
  margin: var(--unit-20) 0 var(--work-group-gap);
}
.bar span {
  background: var(--tone);
}
.legend {
  display: flex;
  gap: var(--work-group-gap);
  flex-wrap: wrap;
}
.legend a {
  font-size: var(--fs-sm);
  color: var(--text-muted);
  font-weight: 400;
}
.legend b {
  color: var(--text);
}
.legend a:before {
  content: '';
  display: inline-block;
  width: var(--space-2);
  height: var(--space-2);
  margin-right: var(--unit-6);
  border-radius: 50%;
  background: var(--tone);
}
@container (max-width:850px) {
  .panes {
    grid-template-columns: minmax(0, 1fr);
  }
  .desk .tile {
    padding: var(--work-group-gap);
  }
  .symbol {
    width: var(--unit-36);
    height: var(--unit-36);
  }
}
@container (max-width:680px) {
  .tiles {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: var(--unit-10);
  }
  .tile a {
    font-size: var(--type-section);
  }
  .panes aside {
    grid-row: auto;
  }
}
@container (max-width:340px) {
  .symbol {
    display: none;
  }
}
</style>
