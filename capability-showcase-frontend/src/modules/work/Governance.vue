<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import PagedList from '../_shared/PagedList.vue'
import AgentMetrics from './AgentMetrics.vue'
import OperationsReport from './OperationsReport.vue'
import { useAuthStore } from '../../stores/auth'
import DepartmentBudget from './DepartmentBudget.vue'
import { computed, ref, watch, nextTick, inject } from 'vue'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useSessionStore } from '../../stores/session'
import { useAbortable } from '../../composables/useAbortable'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { root } from './assets'
import { rows, useRead } from './read'
import ResultTable from '../_shared/ResultTable.vue'
import { routeLocationKey, routerKey } from 'vue-router'
const route = inject(routeLocationKey, null)
const router = inject(routerKey, null)
interface Event {
  at: number
  user: string
  operation: string
  resource: string
  status: number
  elapsed: number
  department?: string
  model?: string
  app?: string
  tokens?: number
  usd?: number
  trace?: string
  inferenceRequest?: string
  nexusProject?: number
  deployment?: string
  revision?: number
}
// 只允许构建配置指定的控制台。链接中只传项目与请求编号，Nexus 独立复核权限。
function inferenceLink(e: Event) {
  if (
    !e.inferenceRequest ||
    !/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(e.inferenceRequest) ||
    !Number.isSafeInteger(e.nexusProject) ||
    !e.nexusProject ||
    e.nexusProject < 1
  )
    return
  const origin = import.meta.env.VITE_NEXUS_CONSOLE_URL || 'http://127.0.0.1:19104'
  try {
    const url = new URL(origin)
    if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password) return
    return url.origin + '/#/usage?project=' + e.nexusProject + '&trace=' + e.inferenceRequest
  } catch {
    return
  }
}
import { useNoticeUpdates } from './feed'
const notices = useNoticeUpdates()
import { checkedQuota, limitLabel, validLimit as isLimit, type Quota } from './requestLimits'
const mode = ref('调用记录'),
  session = useSessionStore(),
  request = useAbortable()
const offset = ref(0),
  user = ref(''),
  selectedUser = ref(''),
  edit = ref<number | string>(''),
  note = ref(''),
  saving = ref(false)
const auth = useAuthStore()
const allowed =
  session.credentialMode !== 'bearer' || auth.hasScope('usage.read') || auth.hasScope('role-admin')
const selectedModel = ref('')
const events = useRead((ctx) => {
  const params = new URLSearchParams({ offset: String(offset.value) })
  if (mode.value === '模型失败') {
    params.set('failures', 'true')
    params.set('days', String(windowDays.value))
    if (selectedModel.value) params.set('model', selectedModel.value)
  }
  return rows<Event>(root + '/events?' + params, ctx)
}, false)
const panels = ['调用概览', '调用记录', '智能体分析', '操作审计', '配额管理'] as const
type Panel = typeof panels[number]
const panelNames: Record<Panel, string> = {
  调用概览: 'overview', 调用记录: 'logs', 智能体分析: 'agents', 操作审计: 'audit', 配额管理: 'quota',
}
const panel = ref<Panel>(allowed ? '调用概览' : '配额管理')
const visitedQuota = ref(!allowed)
const logPanel = ref<HTMLElement>()
const windowDays = ref(1)
const cutoff = ref(0)

function navigate(name: Panel, days?: number, model = '') {
  if (!route || !router) return applyPanel(name, days, model)
  const query = {
    ...route.query,
    panel: name === '调用概览' ? undefined : panelNames[name],
    failures: days ? 'true' : undefined,
    model: days && model ? model : undefined,
    days: days ? String(days) : undefined,
  }
  const target = { query, hash: '' }
  // 退出通知中的配额锚点后，后退仍应回到通知。报表下钻则保留原视图。
  if (route.hash === '#department' || route.hash === '#quota') void router.replace(target)
  else void router.push(target)
}
function openPanel(name: Panel) {
  if (panel.value !== name) void navigate(name)
}
function selectMode(tab: string) {
  void navigate('调用记录', tab === '模型失败' ? windowDays.value : undefined)
}
function showFailures(days: number, model = '') {
  void navigate('调用记录', days, model)
}
async function applyPanel(name: Panel, days?: number, model = '', hash = '') {
  const focusLog = !!days && (panel.value !== name || (selectedModel.value && !model))
  panel.value = name
  selectedModel.value = days ? model : ''
  windowDays.value = days ?? 1
  mode.value = days ? '模型失败' : name
  if (name === '调用记录' || name === '操作审计') turn(0)
  else events.reset()
  await nextTick()
  const target = hash ? document.getElementById(hash.slice(1)) : focusLog ? logPanel.value : null
  target?.focus({ preventScroll: true })
  target?.scrollIntoView?.({ block: 'start' })
}
watch(
  () => route?.fullPath,
  () => {
    if (!route) return
    const { hash, query } = route
    const anchor = hash === '#department' || hash === '#quota' ? hash : ''
    if (!allowed || anchor) return applyPanel('配额管理', undefined, '', anchor)
    // 兼容接入检查页只有 model 的旧地址。仅接受服务支持的时间窗和已登记视图。
    const model = typeof query.model === 'string' && query.model.length <= 256 ? query.model : ''
    const failures = query.failures === 'true' || (!!model && query.failures == null)
    const name = panels.find(p => panelNames[p] === query.panel) ?? (failures ? '调用记录' : '调用概览')
    const days = query.days === '7' || query.days === '30' ? Number(query.days) : 1
    return applyPanel(name, name === '调用记录' && failures ? days : undefined, model)
  },
  { immediate: true },
)
const quota = useRead(
  async (ctx) => {
    const target = selectedUser.value
    return checkedQuota(await governanceJson<Quota>(root + '/quota?user=' + encodeURIComponent(target), ctx), target)
  },
  !allowed,
)
const adminQuery = ref(false)
const verifyQuota = ref(false)
async function reloadQuota() {
  await quota.load()
  if (verifyQuota.value && quota.data.value) {
    verifyQuota.value = false
    note.value = '已重读配额，请核对当前上限。'
  }
}
watch(quota.data, (value) => {
  if (!value) return
  adminQuery.value = value.admin && (session.credentialMode !== 'bearer' || auth.hasScope('role-admin'))
  notices?.quota(value, !selectedUser.value)
})
const changedUser = computed(() => selectedUser.value !== user.value.trim())
const validLimit = computed(() => isLimit(edit.value))
function queryUser() {
  if (saving.value || quota.busy.value || !adminQuery.value) return
  verifyQuota.value = false
  selectedUser.value = user.value.trim()
  edit.value = ''
  note.value = ''
  void quota.load()
}
// 首次进入配额时再读取，切回概览仍保留部门查询和编辑中的上限。
watch(
  panel,
  (name) => {
    if (name !== '配额管理' || visitedQuota.value) return
    visitedQuota.value = true
    void quota.load()
  },
  { immediate: true },
)
import AuditHistory from './AuditHistory.vue'
const traceInput = ref(''),
  trace = ref('')
const chain = useRead((ctx) => rows<Event>(root + '/traces/' + trace.value, ctx), false)
const tracePanel = ref<HTMLElement>()
async function lookup(id: unknown) {
  if (typeof id !== 'string' || !/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(id)) return
  traceInput.value = id
  findTrace()
  await nextTick()
  tracePanel.value?.focus()
  tracePanel.value?.scrollIntoView?.({ block: 'start' })
}
function findTrace() {
  trace.value = traceInput.value.trim().toLowerCase()
  void chain.load()
}
const records = computed(() =>
  (events.data.value || [])
    .filter(
      (e) =>
        mode.value !== '模型失败' ||
        (e.operation === 'MODEL' &&
          e.status >= 400 &&
          e.at >= cutoff.value &&
          (!selectedModel.value || (e.model?.trim() ? e.model : '未标记') === selectedModel.value)),
    )
    .filter((e) => (mode.value === '操作审计' ? e.operation !== 'MODEL' && e.operation !== 'GET' : true))
    .map((e) => ({
      时间: knowledgeDate(e.at),
      用户: e.user,
      部门: e.department,
      操作: e.operation,
      模块: e.resource,
      状态: e.status,
      毫秒: e.elapsed,
      模型: e.model,
      应用: e.app,
      Token: e.tokens ?? (e.operation === 'MODEL' ? '未上报' : '—'),
      估算美元: e.usd ?? (e.operation === 'MODEL' ? '未计价' : '—'),
      请求标识: e.trace,
    })),
)
async function update(isTenant: boolean) {
  const q = quota.data.value
  if (
    !q ||
    !q.admin ||
    (session.credentialMode === 'bearer' && !auth.hasScope('role-admin')) ||
    saving.value ||
    changedUser.value ||
    verifyQuota.value ||
    !validLimit.value ||
    edit.value === (isTenant ? q.tenantLimit : q.userLimit)
  )
    return
  const limit = edit.value
  if (!isLimit(limit)) return
  const who = isTenant ? '当前租户' : '用户「' + q.user + '」'
  const expected = isTenant ? q.tenantLimit : q.userLimit
  const message = [
    '确认修改' + who + '的每日请求上限？',
    limitLabel(expected) + ' → ' + limitLabel(limit),
    isTenant ? '立即生效，影响当前租户的全部成员。' : '立即生效，仅修改此用户。',
  ].join('\n')
  if (!(await ask(message, isTenant ? '更新租户上限' : '更新用户上限'))) return
  if (q !== quota.data.value || changedUser.value || limit !== edit.value || saving.value || verifyQuota.value) return
  saving.value = true
  note.value = ''
  const { signal } = request.fresh()
  try {
    // 租户级更新返回操作者的配额视图，不能按当前检索的用户判断租户回执。
    const saved = checkedQuota(await governanceJson<Quota>(root + '/quota', session.runContext(signal), 'PUT', {
      user: isTenant ? '' : q.user,
      limit,
      expected,
    }), isTenant ? '' : q.user)
    if (signal.aborted) return
    if (!saved.admin || (isTenant ? saved.tenantLimit : saved.userLimit) !== limit) {
      throw new Error('返回的上限与提交值不一致。')
    }
    edit.value = ''
    notices?.quota(saved, isTenant || !selectedUser.value)
    note.value = who + '的配额已保存。'
    await quota.load()
    const latest = quota.data.value
    if (latest && (isTenant ? latest.tenantLimit : latest.userLimit) !== limit) {
      note.value = who + '的上限已再次变化，请核对最新配额。'
    }
  } catch (e) {
    if (!signal.aborted) {
      verifyQuota.value = true
      note.value = humanizeError(e) + ' 无法确认' + who + '的修改结果，请刷新配额核对后再操作。'
    }
  } finally {
    saving.value = false
  }
}
function turn(n: number) {
  if (!n) cutoff.value = Date.now() - windowDays.value * 86400000
  offset.value = n
  void events.load()
}
</script>
<template>
  <div class="work">
    <PageHeading icon="analytics" title="运营与审计" hint="按业务视图查看运行情况，追查用量与操作记录。">
      <RouterLink v-if="session.credentialMode !== 'bearer' || auth.hasScope('usage.read')" to="/work/usage"
        >当日预算</RouterLink
      >
    </PageHeading>
    <nav class="work-tabs" v-if="allowed" aria-label="运营视图">
      <button v-for="name in panels" :key="name" :aria-pressed="panel === name" @click="openPanel(name)">
        {{ name }}
      </button>
    </nav>
    <OperationsReport v-if="allowed" v-show="panel === '调用概览'" @failures="showFailures" />
    <p v-else class="box">查看租户报表和调用记录需要 usage.read 权限或管理员角色。仍可在下方查看个人配额。</p>
    <AgentMetrics v-if="allowed && panel === '智能体分析'" />
    <template v-if="allowed && (panel === '调用记录' || panel === '操作审计')">
      <section ref="logPanel" tabindex="-1" class="box stack">
        <div class="line">
          <h2 v-if="panel === '操作审计'">操作审计</h2>
          <div v-else class="row">
            <button
              v-for="t in ['调用记录', '模型失败']"
              :key="t"
              class="btn"
              :class="mode === t ? 'btn--primary' : 'btn--ghost'"
              :aria-pressed="mode === t"
              @click="mode !== t && selectMode(t)"
            >
              {{ t === '调用记录' ? '全部调用' : t }}
            </button>
          </div>
          <button class="link" :disabled="events.busy.value" @click="turn(offset)">刷新本批</button>
        </div>
        <div class="log-scope">
          <template v-if="mode === '模型失败'">
            <div class="log-range">
              <label>
                失败范围
                <select :value="windowDays" @change="showFailures(Number(($event.target as HTMLSelectElement).value), selectedModel)">
                  <option :value="1">近 24 小时</option>
                  <option :value="7">近 7 天</option>
                  <option :value="30">近 30 天</option>
                </select>
              </label>
              <small>模型调用 · 状态码 ≥ 400</small>
            </div>
            <div v-if="selectedModel" class="model-filter">
              <small>当前模型</small>
              <strong>{{ selectedModel }}</strong>
              <button class="link" @click="selectMode('模型失败')">查看所有模型</button>
            </div>
          </template>
          <small v-else>{{ panel === '操作审计' ? '排除 GET 请求和模型调用' : '已认证网关访问与对话服务模型调用' }}</small>
          <small>北京时间 · 最多保留近 30 天的 1 万条记录，每批最多 500 条。表内筛选和导出仅作用于本批。</small>
        </div>
        <div v-if="events.error.value" class="problem log-error" role="alert">
          <strong>第 {{ offset / 500 + 1 }} 批读取失败</strong>
          <span>{{ events.error.value }}</span>
          <div class="row">
            <button class="btn btn--ghost" @click="turn(offset)">重试本批</button>
            <button v-if="offset" class="link" @click="turn(offset - 500)">上一批</button>
          </div>
        </div>
        <p v-else-if="events.busy.value" role="status">正在读取第 {{ offset / 500 + 1 }} 批…</p>
        <ResultTable v-else-if="records.length" :key="mode + offset + windowDays" :rows="records">
          <template #detail="{ row, dismiss }"
            ><div class="stack">
              <AuditHistory
                v-if="typeof row.模块 === 'string' && /^workspace\/assets\/[a-f0-9-]{36}$/i.test(row.模块)"
                :id="row.模块.split('/')[2]"
              />
              <RouterLink
                v-if="row.模型 && (session.credentialMode !== 'bearer' || auth.hasScope('role-admin'))"
                to="/work/models"
                >检查模型路由 →</RouterLink
              >
              <button
                v-if="
                  typeof row.请求标识 === 'string' &&
                  /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(row.请求标识)
                "
                class="btn btn--primary"
                @click="dismiss(); lookup(row.请求标识)"
              >
                追踪此请求
              </button>
            </div>
          </template>
          ></ResultTable
        >
        <p v-else>本批没有匹配的记录</p>
        <div v-if="events.data.value && (offset || events.data.value.length === 500)" class="row">
          <button class="link" :disabled="!offset" @click="turn(offset - 500)">上一批</button>
          <span>第 {{ offset / 500 + 1 }} 批</span>
          <button
            class="link"
            :disabled="events.data.value?.length !== 500 || offset >= 9500"
            @click="turn(offset + 500)"
          >
            下一批
          </button>
        </div>
      </section>
      <section class="box stack" ref="tracePanel" tabindex="-1">
        <h2>模型调用追踪</h2>
        <form class="row" @submit.prevent="findTrace">
          <input
            v-model="traceInput"
            placeholder="粘贴调用记录中的请求标识"
            required
            maxlength="36"
            pattern="[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
            aria-label="调用标识"
          />
          <button class="btn btn--ghost" :disabled="chain.busy.value">查询调用链</button>
        </form>
        <p class="problem" v-if="chain.error.value">{{ chain.error.value }}</p>
        <small v-if="chain.data.value">调用 {{ trace }} · 按完成时间排列，仅显示账本保留的模型记录</small>
        <p v-if="chain.data.value?.length === 0">没有匹配记录，请核对调用标识和保留期限。</p>
        <PagedList :rows="chain.data.value ?? []" label="调用链" v-slot="{ items: subset }"
          ><ol v-if="chain.data.value?.length">
            <li v-for="(e, i) in subset" :key="i">
              {{ knowledgeDate(e.at) }} · {{ e.model || '未标记' }} · {{ e.status }} · {{ e.elapsed }} ms ·
              {{ e.tokens ?? '未上报' }} Token
              <a v-if="inferenceLink(e)" :href="inferenceLink(e)" target="_blank" rel="noopener noreferrer">
                查看推理详情 · 项目 {{ e.nexusProject }} · {{ e.deployment }} v{{ e.revision }}
              </a>
            </li>
          </ol></PagedList
        >
      </section>
    </template>
    <div v-if="visitedQuota" v-show="panel === '配额管理'">
      <section id="quota" tabindex="-1" class="box stack">
        <div class="line">
          <h2>每日请求配额</h2>
          <button class="link" :disabled="saving || quota.busy.value" @click="reloadQuota">刷新配额</button>
        </div>
        <form v-if="adminQuery" class="row" @submit.prevent="queryUser">
          <label>用户 ID
            <input placeholder="用户 ID，留空查本人" v-model="user" maxlength="128" :disabled="saving || quota.busy.value" />
          </label>
          <button class="btn btn--ghost" :disabled="saving || quota.busy.value">查询用户</button>
        </form>
        <p v-if="changedUser && adminQuery" role="status">查询条件已更改，请先查询用户再调整配额。</p>
        <p v-if="quota.busy.value" role="status">正在读取配额…</p>
        <p v-if="quota.error.value" class="problem" role="alert">
          {{ selectedUser || '本人' }}的配额读取失败。{{ quota.error.value }}
          <button class="link" :disabled="saving" @click="reloadQuota">重试原查询</button>
        </p>
        <template v-if="quota.data.value">
          <p>
            租户 {{ quota.data.value.tenantUsed < 0 ? '用量受限' : quota.data.value.tenantUsed }} /
            {{ quota.data.value.tenantLimit || '不限' }}　{{ quota.data.value.user }} ·
            {{ quota.data.value.userUsed }} / {{ quota.data.value.userLimit || '不限' }}
          </p>
          <small
            >北京时间零点重置。计入对话、智能体、分析、提取、视觉与语音模块的 POST
            请求，工作台只计生成与探测。与 Token 预算分别生效。</small
          >
          <template v-if="adminQuery && quota.data.value.admin">
            <div class="row">
              <label>新上限（0 为不限）
                <input type="number" min="0" max="100000000" v-model.number="edit" :disabled="saving || changedUser" />
              </label>
              <button
                class="btn btn--ghost"
                :disabled="saving || changedUser || verifyQuota || !validLimit || edit === quota.data.value.userLimit"
                @click="update(false)"
              >修改 {{ quota.data.value.user }} 配额</button>
              <button
                class="btn btn--ghost"
                :disabled="saving || changedUser || verifyQuota || !validLimit || edit === quota.data.value.tenantLimit"
                @click="update(true)"
              >修改租户配额</button>
            </div>
            <p v-if="edit !== '' && !validLimit" class="problem" role="alert">请输入 0 至 100000000 的整数。</p>
          </template>
        </template>
        <p v-if="note" :role="verifyQuota ? 'alert' : 'status'" :class="{ problem: verifyQuota }">{{ note }}</p>
      </section>
      <DepartmentBudget id="department" tabindex="-1" />
    </div>
  </div>
</template>

<style scoped>
.log-scope,
.log-error {
  display: grid;
  gap: var(--space-2);
}
.log-range,
.log-range label,
.model-filter {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2) var(--space-3);
}
.model-filter {
  padding: var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--surface-2);
}
.model-filter strong {
  flex: 1 1 var(--card-min);
  min-width: 0;
  overflow-wrap: anywhere;
  font-weight: var(--fw-semibold);
}
.model-filter button {
  min-height: var(--unit-36);
}
@media (max-width: 640px) {
  .model-filter strong {
    order: 1;
    flex-basis: 100%;
  }
  .model-filter button {
    margin-inline-start: auto;
  }
}
</style>
