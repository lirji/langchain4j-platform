<script setup lang="ts">
import { beijingTime } from '../../utils/beijingTime'
import PageHeading from '../_shared/PageHeading.vue'
import PagedList from '../_shared/PagedList.vue'
import { computed, watch, ref, onMounted, onUnmounted } from 'vue'
import { alarmThreshold, inAlarm } from './alerts'
import { governanceJson } from '../../api/governanceTransport'
import { listDocumentsPaged } from '../../api/knowledge'
import { listJobs, rows, useRead } from './read'
import { list, root } from './assets'
import type { RunContext } from '../../types/api'
import { humanizeError } from '../../api/errors'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
const auth = useAuthStore(),
  session = useSessionStore()
import { useWorkspacePermissions } from './permissions'
const { deniedScope } = useWorkspacePermissions()
const canReadUsage =
  session.credentialMode !== 'bearer' || auth.hasScope('role-admin') || auth.hasScope('usage.read')
type Check = { name: string; to: string; state: string; info: string; ms: number }
type Model = { label: string; calls: number; failures: number; elapsed: number }
const attention = ref(false)
const auto = ref(false)
async function inspect(
  ctx: RunContext,
  name: string,
  to: string,
  read: () => Promise<[string, string]>,
): Promise<Check> {
  const started = performance.now()
  try {
    const [state, info] = await read()
    return { name, to, state, info, ms: Math.round(performance.now() - started) }
  } catch (e) {
    if (ctx.signal?.aborted) throw e
    return { name, to, state: '未确认', info: humanizeError(e), ms: Math.round(performance.now() - started) }
  }
}
const report = useRead(async (ctx) => {
  const checks = await Promise.all([
    inspect(ctx, '模型接入', '/work/models', async () => {
      const c = await governanceJson<{ models: string[]; rag: boolean; mcp: boolean }>(root + '/catalog', ctx)
      return [
        c.models.length ? '已配置' : '待配置',
        (c.models.join('、') || '缺少模型别名') +
          ' · 检索客户端' +
          (c.rag ? '已配置' : '未配置') +
          ' · MCP ' +
          (c.mcp ? '已配置' : '未配置'),
      ]
    }),
    ...[
      ['route', '模型路由', '/work/models'],
      ['agent', '智能体', '/work/studio'],
      ['app', '应用', '/work/applications'],
    ].map(([kind, name, to]) =>
      inspect(ctx, name, to, async () => {
        const data = await list(kind, ctx, 0, '', true)
        return [
          data.length ? '已发布' : '待发布',
          data.length
            ? '可见发布版 ' + data.length + (data.length === 50 ? '+' : '') + ' 个'
            : '尚无可见发布版',
        ]
      }),
    ),
    inspect(ctx, '文档目录', '/work/libraries', async () => {
      const page = await listDocumentsPaged('tenant', 1, 10, ctx)
      if (!Number.isInteger(page.total)) throw new Error('缺少文档总数')
      return ['可访问', '当前租户 ' + page.total + ' 份文档']
    }),
    inspect(ctx, '我的任务', '/work/tasks', async () => {
      const jobs = await listJobs(ctx)
      const count = (s: string) => jobs.filter((j) => j.status === s).length
      return [
        count('FAILED') ? '有失败' : '可访问',
        '最近 ' +
          jobs.length +
          ' 条中，排队 ' +
          count('PENDING') +
          ' · 运行 ' +
          count('RUNNING') +
          ' · 失败 ' +
          count('FAILED'),
      ]
    }),
    inspect(ctx, '个人请求配额', '/work/operations#quota', async () => {
      const q = await governanceJson<{ userUsed: number; userLimit: number }>(root + '/quota', ctx)
      return [
        q.userLimit && q.userUsed >= q.userLimit
          ? '已用尽'
          : q.userLimit && q.userUsed >= q.userLimit * 0.8
            ? '接近上限'
            : '可访问',
        '今日 ' + q.userUsed + ' / ' + (q.userLimit || '不限'),
      ]
    }),
  ])
  let models: Model[] = []
  let problem = ''
  if (canReadUsage)
    try {
      models = await rows<Model>(root + '/summary?group=model&days=1', ctx)
    } catch (e) {
      problem = humanizeError(e)
    }
  return { checks, models, problem, at: beijingTime(Date.now()) }
})
function needsAttention(c: Check) {
  return !['可访问', '已配置', '已发布'].includes(c.state)
}
const checks = computed(() =>
  [...(report.data.value?.checks || [])].sort(
    (a, b) => Number(needsAttention(b)) - Number(needsAttention(a)),
  ),
)
import { inject } from 'vue'
import { routeLocationKey } from 'vue-router'
const route = inject(routeLocationKey, null)
const models = computed(() =>
  [...(report.data.value?.models || [])].sort(
    (a, b) =>
      Number(b.label === route?.query.model) - Number(a.label === route?.query.model) ||
      Number(inAlarm(b)) - Number(inAlarm(a)),
  ),
)
const modelPanel = ref<HTMLElement>()
watch(
  modelPanel,
  (el) => {
    if (el && location.hash === '#models') el.focus()
  },
  { flush: 'post' },
)
let timer: ReturnType<typeof setInterval>
onMounted(() => {
  timer = setInterval(() => {
    if (auto.value && !document.hidden && !report.busy.value) void report.load()
  }, 60000)
})
onUnmounted(() => clearInterval(timer))
</script>
<template>
  <div class="work">
    <PageHeading icon="pulse" title="接入与运行检查">
      <template #hint>
        <p class="muted">
          按当前账号读取业务接口，不调用模型。耗时含网络往返。按模型路由、智能体、应用的顺序发布。
        </p>
      </template>
      <div class="row">
        <label><input type="checkbox" v-model="auto" /> 每分钟刷新</label
        ><button class="btn btn--ghost" :disabled="report.busy.value" @click="report.load">重新检查</button>
      </div>
    </PageHeading>
    <p v-if="report.busy.value" role="status">正在检查…</p>
    <p v-if="report.error.value" class="problem">{{ report.error.value }}</p>
    <template v-if="report.data.value">
      <section class="box stack">
        <h2>业务检查 · {{ checks.filter(needsAttention).length }} 项需关注 · {{ report.data.value.at }}</h2>
        <label><input type="checkbox" v-model="attention" />仅看需关注项</label>
        <progress
          aria-label="无需关注的检查项"
          :value="checks.filter((c) => !needsAttention(c)).length"
          :max="checks.length || 1"
        />
        <RouterLink
          class="line divider"
          v-for="c in attention ? checks.filter(needsAttention) : checks"
          :key="c.name"
          :to="deniedScope(c.to) ? '/work/access' : c.to"
        >
          <div>
            <b :class="{ problem: needsAttention(c) }">{{ c.name }} · {{ c.state }}</b>
            <p class="muted">{{ c.info }}</p>
          </div>
          <span>{{ c.ms }} ms {{ deniedScope(c.to) ? '· 查看权限' : '' }} →</span>
        </RouterLink>
      </section>
      <section id="models" tabindex="-1" ref="modelPanel" class="box stack" v-if="canReadUsage">
        <div class="line">
          <h2>
            近 24 小时模型表现<span v-if="models.some(inAlarm)">
              · {{ models.filter(inAlarm).length }} 个告警</span
            >
          </h2>
          <RouterLink to="/work/operations">查看趋势 →</RouterLink>
        </div>
        <p :class="{ problem: report.data.value.models.some(inAlarm) }">告警条件 · {{ alarmThreshold }}</p>
        <small>依据账本保留的实际调用，最多 1 万条事件。无调用时无法判断模型可用性。</small>
        <p v-if="report.data.value.problem" class="problem">{{ report.data.value.problem }}</p>
        <p v-else-if="!report.data.value.models.length">暂无模型调用记录</p>
        <PagedList :rows="models ?? []" label="模型表现" v-slot="{ items: subset }"
          ><div v-for="m in subset" class="line divider" :key="m.label">
            <b :class="{ state: m.label === route?.query.model }"
              >{{ m.label }}{{ inAlarm(m) ? ' · 告警' : '' }}</b
            ><span v-if="!m.calls">暂无调用</span
            ><span v-else :class="{ problem: inAlarm(m) }"
              >{{ m.calls }} 次 · {{ m.failures }} 失败 · 成功率
              {{ ((1 - m.failures / m.calls) * 100).toFixed(1) }}% · 平均
              {{ Math.round(m.elapsed / m.calls) }} ms</span
            >
            <RouterLink v-if="m.failures" :to="{ path: '/work/operations', query: { model: m.label } }"
              >排查失败 →</RouterLink
            >
          </div></PagedList
        >
      </section>
    </template>
  </div>
</template>
