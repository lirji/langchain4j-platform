<script setup lang="ts">
import { takeActionKey } from '../../utils/keyboard'
import { useSearchTarget } from './searchTarget'
import PendingSearch from './PendingSearch.vue'
import PageHeading from '../_shared/PageHeading.vue'
import { usePendingChanges, useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import PagedList from '../_shared/PagedList.vue'
import { usePageSize, usePreferences, toggle } from './preferences'
import AssetFilters from './AssetFilters.vue'
import { useRoute } from 'vue-router'
const route = useRoute()
const prefs = usePreferences()
const pageSize = usePageSize(),
  scopeFilter = ref(''),
  sortOrder = ref('updated')
import ReleasePreview from './ReleasePreview.vue'
import ReleaseImpact from './ReleaseImpact.vue'
import AssetPicker from './AssetPicker.vue'
import Icon from '../../components/layout/navigation/NavModuleIcon.vue'
import { computed, nextTick, ref, watch } from 'vue'
import { useSessionStore } from '../../stores/session'
import { governanceJson } from '../../api/governanceTransport'
import { ApiError, humanizeError } from '../../api/errors'
import { useAbortable } from '../../composables/useAbortable'
import { requestUuid } from '../../utils/requestUuid'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { useRead } from './read'
import { root, list, history, save, type Asset, states } from './assets'
import { onBeforeRouteLeave } from 'vue-router'
const props = defineProps<{ kind: string; title: string }>()
const guided = ['agent', 'app'].includes(props.kind)
const noun = props.kind === 'agent' ? '智能体' : '应用'
const steps =
  props.kind === 'agent' ? ['基础配置', '调试效果', '发布设置'] : ['绑定智能体', '发布设置', '调用与密钥']
const tab = ref(steps[0])
const choosing = ref(true)
const editor = ref<HTMLElement>()
const results = ref<HTMLElement>()
const session = useSessionStore(),
  request = useAbortable(),
  offset = ref(0)
const catalog = useRead((ctx) =>
  governanceJson<{ models: string[]; mcp: boolean; rag: boolean; admin: boolean }>(root + '/catalog', ctx),
)
const plugins = useRead(
  (ctx) => governanceJson<{ id: string; enabled: boolean }[]>(root + '/plugins', ctx),
  props.kind === 'agent',
)
const available = (id: string) => plugins.data.value?.some((v) => v.id === id && v.enabled)
import { useDesk } from './desk'
import ModelDuel from './ModelDuel.vue'
import { onBeforeUnmount } from 'vue'
const memo = useDesk('studio:' + props.kind, () => ({
  term: '',
  offset: 0,
  sort: 'updated',
  state: '',
  size: pageSize.value,
  drafts: ref<Asset[]>([]),
}))
if (!route.query.term) {
  offset.value = memo.offset
  sortOrder.value = memo.sort
  scopeFilter.value = memo.state
  pageSize.value = memo.size
}
const term = ref(String(route.query.term ?? memo.term).trim())
const market = ref(false)
const items = useRead((ctx) =>
  list(
    props.kind,
    ctx,
    offset.value,
    term.value,
    market.value,
    pageSize.value + 1,
    scopeFilter.value,
    sortOrder.value,
  ),
)
const keyState = ref('')
const member = ref('')
async function checkKey() {
  const v = draft.value
  if (!v || busy.value) return
  const { signal } = request.fresh()
  busy.value = true
  keyState.value = ''
  try {
    const { seconds } = await governanceJson<{ seconds: number }>(
      root + '/keys/' + v.id,
      session.runContext(signal),
    )
    if (!signal.aborted)
      keyState.value =
        seconds === -2
          ? '未设置或已过期'
          : seconds === -1
            ? '未设置有效期，请轮换'
            : (seconds < 604800 ? '即将过期 · ' : '') + '剩余约 ' + Math.ceil(seconds / 3600) + ' 小时'
  } catch (e) {
    if (!signal.aborted) keyState.value = humanizeError(e)
  } finally {
    busy.value = false
  }
}
const sample = ref(0),
  secret = ref('')
const draft = ref<Asset>(),
  versions = ref<Asset[]>([]),
  dirty = ref(false),
  busy = ref(false)
const question = ref(''),
  note = ref(''),
  error = ref(''),
  output = ref(''),
  search = ref(term.value)
const backups = memo.drafts
function discard(id: string) {
  backups.value = backups.value.filter((a) => a.id !== id)
}
async function resume(v: Asset) {
  if (await choose(v)) dirty.value = true
}
watch(
  [draft, dirty],
  () => {
    const a = draft.value
    if (!dirty.value || !a?.mine) return
    backups.value = [JSON.parse(JSON.stringify(a)), ...backups.value.filter((v) => v.id !== a.id)].slice(
      0,
      12,
    )
  },
  { deep: true },
)
onBeforeUnmount(() =>
  Object.assign(memo, {
    term: term.value,
    offset: offset.value,
    sort: sortOrder.value,
    state: scopeFilter.value,
    size: pageSize.value,
  }),
)
function changes(a: Asset, b: Asset) {
  const values = (v: Asset): Record<string, unknown> => ({
    名称: v.title,
    状态: states[v.state],
    模型或依赖: v.config.model,
    提示词: v.config.prompt,
    工具: v.config.tool,
    知识集合: v.config.library,
    供应商: v.config.provider,
    备用模型: v.config.fallback,
    每分钟限额: v.config.rpm,
    锁定版本: JSON.stringify(v.config.pins),
  })
  const old = values(a),
    next = values(b)
  return Object.keys(old)
    .filter((k) => old[k] !== next[k])
    .map((k) => ({ key: k, from: old[k], to: next[k] }))
}
const filtered = items.data
const readFailures = computed(() => {
  const groups = new Map<string, string[]>()
  for (const [name, panel] of [['模型目录', catalog], ['配置列表', items], ['插件列表', plugins]] as const) {
    const message = panel.error.value
    if (message) groups.set(message, [...(groups.get(message) ?? []), name])
  }
  return Array.from(groups, ([message, names]) => ({ message, names: names.join('、') }))
})
function retryFailedReads() {
  if (catalog.error.value) void catalog.load()
  if (items.error.value) void items.load()
  if (plugins.error.value) void plugins.load()
}
import { useWorkspacePermissions } from './permissions'
const { can } = useWorkspacePermissions()
// 目录尚未返回时保持只读，避免把服务故障解释为缺少角色。
const awaitingCatalog = computed(() =>
  props.kind === 'route' && can('role-admin') && !catalog.data.value,
)
const permitted = computed(() =>
  props.kind === 'route' ? can('role-admin') && catalog.data.value?.admin === true : can('agent'),
)
const valid = computed(
  () =>
    !!draft.value?.title.trim() &&
    (props.kind === 'route'
      ? draft.value.config.model && draft.value.config.provider?.trim() && draft.value.config.rpm
      : props.kind === 'app'
        ? draft.value.config.model
        : draft.value.config.prompt?.trim() && draft.value.config.model),
)
const missing = computed(() => {
  const v = draft.value
  if (!v) return []
  const fields = []
  if (!v.title.trim()) fields.push('名称')
  if (props.kind === 'agent' && !v.config.prompt?.trim()) fields.push('目标提示词')
  if (!v.config.model) fields.push(props.kind === 'agent' ? '模型路由' : '已发布的智能体')
  return fields
})
// 草稿与生效版本独立，按服务端返回值展示。每次切换时取消旧查询。
const liveRequest = useAbortable()
const live = ref<Asset>()
const liveMessage = ref('')
async function refreshLive() {
  const v = draft.value
  liveRequest.abort()
  live.value = undefined
  liveMessage.value = ''
  if (!guided || !v?.revision) return
  const { signal } = liveRequest.fresh()
  liveMessage.value = '正在核对发布状态…'
  try {
    const result = await governanceJson<Asset>(root + '/assets/' + v.id, session.runContext(signal))
    if (signal.aborted) return
    if (result?.id !== v.id || result.kind !== props.kind || !['TEAM', 'PERSONAL'].includes(result.state))
      throw new Error('无法确认发布状态')
    live.value = result
    liveMessage.value = ''
  } catch (e) {
    if (!signal.aborted)
      liveMessage.value =
        e instanceof ApiError && e.status === 404
          ? '暂无可访问的发布版'
          : '发布状态未确认 · ' + humanizeError(e)
  }
}
watch(draft, refreshLive, { flush: 'sync' })
function toggleList() {
  choosing.value = !choosing.value
  secret.value = ''
  if (!choosing.value) return focusEditor()
  void nextTick(() => {
    const current = results.value?.querySelector<HTMLButtonElement>('.card[aria-pressed="true"]')
    const target = current ?? results.value
    target?.focus({ preventScroll: true })
    target?.scrollIntoView?.({ block: 'nearest' })
  })
}
function focusEditor() {
  void nextTick(() => {
    editor.value?.focus({ preventScroll: true })
    editor.value?.scrollIntoView?.({ block: 'start' })
  })
}
function switchStep(step: string) {
  if (step !== '调用与密钥') secret.value = ''
  tab.value = step
  if (step !== steps[0]) void refreshLive()
  focusEditor()
}
usePendingChanges(() => dirty.value || busy.value)
async function configure(v: Asset) {
  if (await choose(v)) switchStep(steps[1])
}
function leave() {
  if (busy.value) return ask('离开后未保存的内容将丢失，已发起的操作可能仍会完成。确认离开？', '仍然离开')
  return !dirty.value || ask('离开后未保存的内容将丢失。确认离开？', '放弃修改')
}
onBeforeRouteLeave(leave)
async function choose(v?: Asset) {
  if (busy.value || !(await leave())) return
  choosing.value = false
  tab.value = steps[0]
  focusEditor()
  draft.value = v
    ? JSON.parse(JSON.stringify(v))
    : {
        id: requestUuid(),
        kind: props.kind,
        state: 'DRAFT',
        revision: 0,
        mine: true,
        createdAt: 0,
        title: '',
        config:
          props.kind === 'route'
            ? { provider: 'LiteLLM', model: catalog.data.value?.models[0], fallback: '', rpm: 30 }
            : { prompt: '', model: '', tool: 'none', library: '' },
      }
  keyState.value = ''
  member.value = ''
  runs.value = []
  secret.value = ''
  sample.value = 0
  versions.value = []
  dirty.value = false
  note.value = error.value = question.value = output.value = ''
  return true
}
const templates = [
  {
    name: '售后客服',
    prompt:
      '依据已授权的售后政策回答。先确认订单状态和用户诉求，列出可行步骤。证据不足时说明需要补充的材料。',
  },
  {
    name: '知识问答',
    prompt: '只使用提供的知识库证据回答。先给结论，再列依据和来源。没有可靠证据时说明未查到。',
  },
  {
    name: '会议纪要',
    prompt: '整理输入的会议记录，分别总结决定、待办、责任人和期限。未明确的字段写待确认。',
  },
]
async function fromTemplate(t: (typeof templates)[number]) {
  if (!(await choose())) return
  draft.value!.title = t.name
  draft.value!.config.prompt = t.prompt
  dirty.value = true
}
async function duplicate(v: Asset) {
  if (!(await choose())) return
  draft.value!.title = (v.title + ' 副本').slice(0, 120)
  const { pins, ...config } = v.config
  draft.value!.config = JSON.parse(JSON.stringify(config))
  dirty.value = true
  note.value = '已复制为独立草稿，发布前请重新确认依赖。'
}
const { target, missing: targetMissing } = useSearchTarget(
  route, term, () => items.data.value?.slice(0, pageSize.value), (value) => {
    search.value = value
    choosing.value = true
    secret.value = ''
    scopeFilter.value = ''
    sortOrder.value = 'updated'
    market.value = false
    searchAll()
  },
)
async function restore(v: Asset) {
  if (!draft.value || !(await leave())) return
  draft.value.config = JSON.parse(JSON.stringify(v.config))
  draft.value.title = v.title
  dirty.value = true
  tab.value = steps[0]
  secret.value = ''
  output.value = ''
  note.value = '已载入 v' + v.revision + '，保存后生成新版本'
}
function resetFilters() {
  scopeFilter.value = ''
  sortOrder.value = 'updated'
  search.value = ''
  market.value = false
  searchAll()
}
function turn(n: number) {
  offset.value = n
  void items.load()
}
async function changePage(n: number) {
  if (items.busy.value) return
  offset.value = n
  await items.load()
  await nextTick()
  if (!choosing.value || offset.value !== n) return
  results.value?.focus({ preventScroll: true })
  results.value?.scrollIntoView?.({ block: 'start' })
}
interface Reply {
  reply: string
  model: string
  elapsed: number
  input?: number
  output?: number
  trace?: string
  sources?: { document: string; title: string; segment: string; version?: string; excerpt: string }[]
  steps?: { stage: string; millis: number; hits?: number }[]
  fallback: boolean
}
const stages: Record<string, string> = {
  ROUTE: '路由与限额',
  RETRIEVAL: '知识检索',
  TOOL_CONFIG: '工具准备',
  PRIMARY_FAILED: '主模型失败',
  MODEL: '模型调用',
  FALLBACK: '备用模型',
}
const runs = ref<{ label: string; reply: Reply; inputQuestion: string }[]>([])
function remember(label: string, reply: Reply) {
  runs.value = [
    { label, reply, inputQuestion: props.kind === 'route' ? '' : question.value.trim() },
    ...runs.value,
  ].slice(0, 6)
}
async function usePrompt(item: Asset) {
  if (draft.value) {
    if (draft.value.config.prompt?.trim() && !(await ask('用所选模板替换当前提示词？', '替换提示词'))) return
    draft.value.config.prompt = item.config.prompt
    dirty.value = true
  }
}
async function manageKey(revoke: boolean, bound = false) {
  const user = member.value.trim()
  if ((!revoke && !live.value) || (bound && !user)) return
  const v = draft.value
  if (
    !v ||
    busy.value ||
    !(await ask(
      revoke
        ? '撤销当前应用密钥？'
        : (bound ? '仅允许用户 ' + user + ' 调用？' : '生成不限定用户的密钥？') +
            '旧密钥立即失效，新密钥仅显示一次。',
      revoke ? '撤销密钥' : '生成密钥',
    ))
  )
    return
  const { signal } = request.fresh()
  busy.value = true
  keyState.value = ''
  secret.value = note.value = error.value = ''
  try {
    const result = await governanceJson<{ secret: string }>(
      root + '/keys/' + v.id + (bound ? '/bound' : ''),
      session.runContext(signal),
      revoke ? 'DELETE' : 'PUT',
      bound ? { user } : undefined,
    )
    if (signal.aborted) return
    secret.value = result?.secret || ''
    note.value = revoke ? '已撤销' : '新密钥有效期 90 天 · ' + (bound ? '仅限 ' + user : '不限定用户')
  } catch (e) {
    if (!signal.aborted) error.value = humanizeError(e) + ' 请核对发布状态。'
  } finally {
    busy.value = false
  }
}
async function act(action: string) {
  const v = draft.value
  if (!v || busy.value || (!permitted.value && action !== 'history')) return
  if (guided && action === 'run' && (dirty.value || !live.value)) return
  if (
    ['TEAM', 'PERSONAL', 'OFF'].includes(action) &&
    !(await ask(
      '确认将「' +
        v.title +
        '」更新至' +
        states[action] +
        '？' +
        (action === 'TEAM'
          ? '当前配置及提示词将对租户成员可见。'
          : action === 'OFF'
            ? '现有调用将无法继续使用此发布版。'
            : '仅本人可访问，其他成员将失去访问权限。'),
      action === 'TEAM' ? '发布到租户' : action === 'OFF' ? '停用发布版' : '发布个人版',
    ))
  )
    return
  if (
    ['test', 'run', 'probe', 'compare'].includes(action) &&
    !(await ask('将调用真实模型，可能产生费用。已绑定的工具可能执行操作，确认继续？', '开始测试'))
  )
    return
  const { signal } = request.fresh(),
    ctx = session.runContext(signal)
  busy.value = true
  note.value = error.value = output.value = ''
  try {
    if (action === 'compare') {
      for (const rev of [sample.value, v.revision]) {
        if (signal.aborted) return
        const reply = await governanceJson<Reply>(root + '/compare/' + v.id + '/' + rev, ctx, 'POST', {
          question: question.value,
        })
        if (signal.aborted) return
        remember('Prompt v' + rev, reply)
        output.value +=
          'v' + rev + ' · ' + reply.model + ' · ' + reply.elapsed + ' ms\n' + reply.reply + '\n\n'
      }
    } else if (action === 'history') {
      const batch = await history(v.id, ctx, versions.value.at(-1)?.revision)
      versions.value.push(...batch)
      if (!batch.length) note.value = '已到最早版本'
    } else if (states[action]) {
      const updated = await save(v, action, ctx)
      if (signal.aborted) return
      sample.value = 0
      secret.value = ''
      keyState.value = ''
      draft.value = updated
      dirty.value = false
      discard(v.id)
      versions.value = []
      market.value = false
      if (guided) {
        tab.value =
          action === 'DRAFT' ? steps[1] : props.kind === 'app' && action !== 'OFF' ? '调用与密钥' : '发布设置'
        focusEditor()
      }
      note.value = '已保存 v' + updated.revision + ' · ' + states[updated.state]
      turn(0)
    } else {
      const probing = action === 'probe'
      const answer = await governanceJson<Reply>(
        root + (probing ? '/probe' : '/' + action + '/' + v.id),
        ctx,
        'POST',
        { question: probing ? v.config.model : question.value },
      )
      if (signal.aborted) return
      remember(probing ? '模型探测' : action === 'run' ? '发布版' : '最新保存版', answer)
      output.value = answer.reply
      note.value =
        answer.model +
        ' · ' +
        answer.elapsed +
        ' ms' +
        (answer.fallback ? ' · 已降级' : '') +
        (probing ? ' · 探测成功' : '')
    }
  } catch (e) {
    if (!signal.aborted)
      error.value =
        e instanceof ApiError && e.status === 409
          ? '版本冲突，请刷新列表核对，编辑内容仍保留。'
          : humanizeError(e)
  } finally {
    busy.value = false
  }
}
function searchAll() {
  term.value = search.value.trim()
  turn(0)
}
function clearRuns() {
  runs.value = []
  output.value = ''
}
</script>
<template>
  <div class="work">
    <PageHeading
      :icon="kind === 'route' ? 'pulse' : kind === 'prompt' ? 'chat' : kind === 'app' ? 'channel' : 'agent'"
      :title="title"
    >
      <template #hint>
        <p class="muted" v-if="kind === 'route'">
          通过已部署的 LiteLLM
          供应商别名路由。每分钟限额按租户和路由共享，主模型限流或服务错误时可切换备用模型。工具调用不自动重放。
        </p>
        <p v-else-if="kind === 'app'" class="muted">
          绑定已发布的智能体。新发布时锁定智能体、路由及知识集合版本，变更后需重新发布，同时校验用户和应用密钥。
        </p>
        <p v-else-if="kind === 'prompt'" class="muted">
          使用同一个问题比较两个已保存的提示词版本。每次比较会请求模型两次。
        </p>
        <p v-else class="muted">
          配置模型、知识集合和工具。草稿只对自己可见；共享前请检查提示词，不要填写凭据。
        </p>
      </template>
      <RouterLink v-if="kind === 'app'" to="/work/studio">{{ permitted ? '配置智能体' : '查看智能体' }} →</RouterLink>
      <RouterLink v-if="kind === 'agent' && can('role-admin')" to="/work/models">管理模型路由 →</RouterLink>
    </PageHeading>
    <div
      v-if="readFailures.length"
      class="line problem"
      role="alert"
    >
      <span v-for="failure in readFailures" :key="failure.message">
        {{ failure.names }}加载失败。{{ failure.message }}
      </span>
      <RouterLink v-if="!session.hasCredential" :to="{ path: '/login', query: { redirect: route.fullPath } }"
        >前往登录</RouterLink
      >
      <button v-else class="link" :disabled="busy" @click="retryFailedReads">重新加载失败项</button>
    </div>
    <p v-if="draft && !permitted && !awaitingCatalog && !catalog.busy.value" class="box muted">
      当前为只读模式。维护配置需要
      {{ kind === 'route' ? '目录管理（role-admin）' : '智能体（agent）' }} 权限。<RouterLink
        to="/work/access"
        >核对本人权限</RouterLink
      >
    </p>
    <ModelDuel v-if="permitted && (kind === 'route' || kind === 'prompt')" />
    <details v-if="permitted && backups.length" class="box">
      <summary>本次会话自动暂存 · {{ backups.length }} 份</summary>
      <small>仅保留最近 12 份，刷新后清空。恢复时保留原版本号，保存时校验冲突。</small>
      <div class="line" v-for="a in backups" :key="a.id">
        <span>{{ a.title || '未命名' }} · v{{ a.revision }}</span>
        <button class="link" @click="resume(a)">恢复暂存</button
        ><button class="link" @click="discard(a.id)">移除</button>
      </div>
    </details>
    <div class="line stack-actions">
      <button v-if="draft" class="link" :disabled="busy" @click="toggleList">
        {{ choosing ? '返回编辑' : '切换配置' }}
      </button>
      <button v-if="permitted" class="btn btn--primary" :disabled="busy" @click="choose()">新建</button>
    </div>
    <div>
      <section v-show="choosing" ref="results" tabindex="-1" aria-label="配置列表" class="box stack sidebar">
        <div class="line">
          <h2>配置列表</h2>
          <span v-if="awaitingCatalog">{{ catalog.error.value ? '暂不可编辑' : '正在核对权限…' }}</span>
          <span v-else-if="!permitted">只读</span><button class="link" :disabled="items.busy.value" @click="items.load">刷新</button>
        </div>
        <details v-if="permitted && kind === 'agent'">
          <summary>从模板快速创建</summary>
          <div class="row">
            <button class="btn btn--ghost" v-for="t in templates" :key="t.name" @click="fromTemplate(t)">
              {{ t.name }}
            </button>
          </div>
        </details>
        <div class="finder">
          <input
            aria-label="按名称跨页搜索"
            type="search"
            v-model="search"
            maxlength="120"
            placeholder="按名称跨页搜索"
            @keydown.enter="takeActionKey($event) && searchAll()"
          /><button class="link" @click="searchAll">搜索</button>
        </div>
        <PendingSearch :draft="search" :applied="term" />
        <div class="line">
          <AssetFilters
            v-model:state="scopeFilter"
            v-model:sort="sortOrder"
            v-model:size="pageSize"
            @change="turn(0)"
          />
          <div class="row">
            <button class="link" @click="prefs.layout = prefs.layout === 'cards' ? 'list' : 'cards'">
              {{ prefs.layout === 'cards' ? '列表视图' : '卡片视图' }}
            </button>
            <button class="link" @click="resetFilters">重置</button>
          </div>
        </div>
        <label class="market" v-if="kind === 'app'"
          ><input type="checkbox" v-model="market" @change="turn(0)" /> 应用市场 · 仅看生效发布版</label
        >
        <p v-if="targetMissing" class="muted" role="status">本页未找到所选配置，请核对名称和访问权限。</p>
        <div v-if="filtered?.length" class="cards" :class="{ compact: prefs.layout === 'list' }">
          <article
            v-for="v in [...filtered.slice(0, pageSize)].sort(
              (a, b) => Number(prefs.stars.includes(b.id)) - Number(prefs.stars.includes(a.id)),
            )"
            :key="v.id"
            class="asset"
          >
            <button class="card" :aria-pressed="v.id === draft?.id" :disabled="busy" @click="choose(v)">
              <span v-if="target === v.id" class="state search-target">搜索目标</span>
              <b>{{ v.title || '未命名配置' }}</b
              ><small>v{{ v.revision }} · {{ states[v.state] }} · {{ v.mine ? '本人' : '来自组织' }}</small>
              <small>{{ v.createdAt ? knowledgeDate(v.createdAt) + ' 北京时间' : '暂无更新时间' }}</small>
            </button>
            <div class="row">
              <button
                class="link"
                :aria-pressed="prefs.stars.includes(v.id)"
                @click="toggle(prefs.stars, v.id)"
              >
                {{ prefs.stars.includes(v.id) ? '★ 已收藏' : '☆ 收藏' }}
              </button>
              <button v-if="permitted" :disabled="busy" class="link" @click="duplicate(v)">复制创建</button>
              <button v-if="guided" class="link" :disabled="busy" @click="configure(v)">
                {{ steps[1] }}
              </button>
            </div>
          </article>
        </div>
        <p v-if="!filtered?.length && !items.error.value && !targetMissing" class="muted">
          {{ items.busy.value ? '正在加载…' : offset ? '本页已没有配置，请返回上一页。' : '本页暂无匹配配置' }}
        </p>
        <nav class="row asset-pages" aria-label="配置分页" v-if="offset || (filtered?.length ?? 0) > pageSize">
          <button class="link" :disabled="items.busy.value || offset === 0" @click="changePage(offset - pageSize)">
            上一页
          </button>
          <span role="status">第 {{ offset / pageSize + 1 }} 页</span>
          <button
            class="link"
            :disabled="(filtered?.length ?? 0) <= pageSize"
            @click="changePage(offset + pageSize)"
          >
            下一页
          </button>
        </nav>
      </section>

      <section v-show="!choosing || !draft" class="box stack editor" ref="editor" tabindex="-1">
        <div v-if="!draft && awaitingCatalog" class="stack" role="status">
          <h2>{{ catalog.error.value ? '暂时无法编辑模型路由' : '正在核对编辑权限…' }}</h2>
          <p v-if="catalog.error.value">模型目录未加载，无法确认编辑权限。请点击「重新加载失败项」重试。</p>
        </div>
        <p v-else-if="!draft && permitted && !items.data.value" class="muted" role="status">
          {{ items.error.value ? '配置列表暂不可用，重新加载后可查看已有配置。' : '正在读取配置列表…' }}
        </p>
        <div v-else-if="!draft && !permitted" class="stack">
          <h2>只读浏览</h2>
          <p>
            <template v-if="filtered?.length">可以从配置列表查看已有内容。</template>新建和修改需要{{
              kind === 'route' ? '目录管理（role-admin）' : '智能体（agent）'
            }}权限。
          </p>
          <RouterLink to="/work/access">查看本人权限 →</RouterLink>
        </div>
        <div v-else-if="!draft && guided" class="guide">
          <Icon :name="kind === 'agent' ? 'agent' : 'upload'" />
          <h2>{{ kind === 'agent' ? '创建一个能完成具体任务的智能体' : '把智能体发布为可调用的应用' }}</h2>
          <p class="muted">{{ filtered?.length ? '从列表选择已有' + noun + '，或从第一步开始。' : '点击「新建」从第一步开始。' }}</p>
          <ol>
            <li v-for="(step, i) in steps" :key="step">
              <b>{{ step }}</b>
              <p>
                {{
                  (kind === 'agent'
                    ? [
                        '说明工作目标，选择已发布的模型路由。',
                        '保存草稿，用真实业务问题检查回答。',
                        '决定仅自己使用或共享给租户成员。',
                      ]
                    : [
                        '选择已发布的智能体，填写应用名称。',
                        '核对可见范围和依赖版本。',
                        '发布后配置调用密钥，查看接入示例。',
                      ])[i]
                }}
              </p>
            </li>
          </ol>
        </div>
        <p v-else-if="!draft" class="empty">{{ filtered?.length ? '选择已有配置，或点击「新建」。' : '点击「新建」创建配置。' }}</p>
        <template v-else>
          <div class="line">
            <h2>{{ draft.title || (guided ? '新建' + noun : '新建配置') }}</h2>
            <span class="state"
              >{{ draft.revision ? 'v' + draft.revision + ' · ' + states[draft.state] : '尚未保存'
              }}{{ dirty ? ' · 未保存' : '' }}</span
            >
          </div>
          <template v-if="guided">
            <div v-if="draft.revision" class="line">
              <small>{{
                live ? '当前生效 · v' + live.revision + ' · ' + states[live.state] : liveMessage
              }}</small
              ><button class="link" :disabled="busy" @click="refreshLive">核对发布状态</button>
            </div>
            <nav class="steps" aria-label="操作步骤">
              <button
                v-for="(step, i) in steps"
                :key="step"
                :aria-pressed="tab === step"
                :disabled="busy"
                @click="switchStep(step)"
              >
                <span>{{ i + 1 }}</span
                >{{ step }}
              </button>
            </nav>
          </template>
          <p class="problem" v-if="error" role="alert">{{ error }}</p>
          <p v-if="busy || note" role="status">{{ busy ? '正在处理…' : note }}</p>
          <fieldset
            v-show="!guided || tab === steps[0]"
            :key="draft.id"
            :disabled="busy || !draft.mine || !permitted"
            class="stack"
            @input="dirty = true"
            @change="dirty = true"
          >
            <label
              >名称<input
                :placeholder="
                  kind === 'agent' ? '例如，售后政策助手' : kind === 'app' ? '例如，客服工作台' : '请输入名称'
                "
                maxlength="120"
                v-model="draft.title"
            /></label>
            <template v-if="kind === 'route'">
              <label>供应商显示名称<input maxlength="80" v-model="draft.config.provider" /></label>
              <label
                >主模型<select v-model="draft.config.model">
                  <option v-for="m in catalog.data.value?.models" :key="m">{{ m }}</option>
                </select></label
              >
              <label
                >备用模型<select v-model="draft.config.fallback">
                  <option value="">不启用</option>
                  <option
                    v-for="m in catalog.data.value?.models"
                    :key="m"
                    :disabled="m === draft.config.model"
                  >
                    {{ m }}
                  </option>
                </select></label
              >
              <label
                >每分钟请求上限<input type="number" min="1" max="10000" v-model.number="draft.config.rpm"
              /></label>
            </template>
            <AssetPicker
              v-else-if="kind === 'app'"
              kind="agent"
              label="发布的智能体"
              empty="请选择"
              v-model="draft.config.model"
              @update:model-value="dirty = true"
            />
            <template v-else>
              <label
                >目标提示词<textarea
                  class="form-control"
                  v-model="draft.config.prompt"
                  placeholder="说明角色、任务和回答边界。例如，根据已发布的售后政策回答问题，缺少依据时请说明并建议转人工。"
                  rows="5"
                  maxlength="8000"
                />
              </label>
              <AssetPicker
                kind="route"
                label="模型路由"
                empty="选择已发布的路由"
                v-model="draft.config.model"
                @update:model-value="dirty = true"
              />
              <details v-if="kind === 'agent'" class="extras">
                <summary>可选配置 · 提示词模板、知识集合与工具</summary>
                <AssetPicker
                  v-if="kind === 'agent'"
                  kind="prompt"
                  label="从 Prompt 中心复制"
                  empty="选择模板"
                  @pick="usePrompt"
                />
                <AssetPicker
                  v-if="kind === 'agent'"
                  kind="library"
                  label="知识集合"
                  empty="不使用知识库"
                  v-model="draft.config.library"
                  @update:model-value="dirty = true"
                />
                <label v-if="kind === 'agent'"
                  >工具<select v-model="draft.config.tool">
                    <option value="none">不使用工具</option>
                    <option value="clock" :disabled="!available('clock')">北京时间</option>
                    <option value="mcp" :disabled="!available('mcp')">
                      MCP 工具组{{ available('mcp') ? '' : '（请检查插件市场）' }}
                    </option>
                  </select></label
                >
              </details>
            </template>
            <div v-if="guided && draft.mine && permitted" class="stack savebar">
              <small>{{
                missing.length
                  ? '还需填写或选择' + missing.join('、')
                  : '必填项已完成。保存草稿不会替换已发布版本。'
              }}</small>
              <div class="row">
                <button
                  class="btn btn--primary"
                  :disabled="!valid || (!dirty && draft.state === 'DRAFT')"
                  @click="act('DRAFT')"
                >
                  保存草稿
                </button>
                <button class="btn btn--ghost" @click="switchStep(steps[1])">下一步 · {{ steps[1] }}</button>
              </div>
            </div>
            <div class="row savebar" v-if="!guided && draft.mine && permitted">
              <button
                v-for="state in ['DRAFT', 'PERSONAL', 'TEAM', 'OFF']"
                :key="state"
                class="btn"
                :class="state === 'PERSONAL' ? 'btn--primary' : 'btn--ghost'"
                :disabled="!valid || (!dirty && draft.state === state && kind !== 'app')"
                @click="act(state)"
              >
                {{ state === 'DRAFT' ? '保存草稿' : states[state] }}
              </button>
            </div>
          </fieldset>
          <template v-if="guided && tab === '发布设置'">
            <h2>发布前核对</h2>
            <p v-if="missing.length">请返回第一步补齐{{ missing.join('、') }}。</p>
            <template v-else>
              <p v-if="dirty || !draft.revision">将直接发布当前编辑内容，包括尚未保存的修改。</p>
              <ReleasePreview
                :key="draft.id + ':' + draft.revision"
                :asset="draft"
                v-slot="{ personal, checking }"
              >
                <template v-if="draft.mine && permitted">
                  <p class="muted">
                    个人发布仅自己可用。共享给租户后，成员可以查看配置，引用的资源也需要对租户共享。
                  </p>
                  <div class="row">
                    <button
                      v-for="state in ['PERSONAL', 'TEAM']"
                      :key="state"
                      class="btn"
                      :class="state === 'PERSONAL' ? 'btn--primary' : 'btn--ghost'"
                      :disabled="
                        busy ||
                        checking ||
                        (state === 'TEAM' && !!personal) ||
                        !valid ||
                        (!dirty && draft.state === state && kind !== 'app')
                      "
                      @click="act(state)"
                    >
                      {{ state === 'TEAM' ? '共享给租户' : '个人发布' }}
                    </button>
                  </div>
                </template>
              </ReleasePreview>
            </template>
            <div v-if="draft.mine && permitted" class="row">
              <button
                v-if="live || (draft.revision && ['TEAM', 'PERSONAL'].includes(draft.state))"
                class="link"
                :disabled="busy || dirty"
                @click="act('OFF')"
              >
                停用发布版
              </button>
            </div>
            <RouterLink v-if="kind === 'agent' && live" to="/work/applications">去发布应用 →</RouterLink>
          </template>
          <div class="row" v-if="!guided || tab === steps[0]">
            <button class="link" v-if="draft.mine && draft.revision" :disabled="busy" @click="act('history')">
              {{ versions.length ? '更早版本' : '版本历史' }}
            </button>
            <button v-if="kind === 'route' && permitted" class="link" :disabled="busy" @click="act('probe')">
              探测主模型
            </button>
          </div>
          <ReleaseImpact
            v-if="
              draft.mine && draft.revision && (kind === 'route' || (kind === 'agent' && tab === '发布设置'))
            "
            :key="draft.id + draft.revision"
            :id="draft.id"
          />
          <details v-if="(!guided || tab === steps[0]) && versions?.length">
            <summary>历史版本 · {{ versions.length }}</summary>
            <PagedList :rows="versions ?? []" label="配置版本" v-slot="{ items: subset }"
              ><details v-for="v in subset" :key="v.revision">
                <summary>
                  v{{ v.revision }} · {{ states[v.state] }} · {{ knowledgeDate(v.createdAt) }}
                </summary>
                <p v-if="!changes(v, draft).length">与当前配置一致</p>
                <div v-for="d in changes(v, draft)" :key="d.key" class="divider">
                  <b>{{ d.key }}</b>
                  <p>{{ d.from ?? '未设置' }} → {{ d.to ?? '未设置' }}</p>
                </div>
                <div class="comparison" v-if="v.config.prompt">
                  <section>
                    <b>历史 v{{ v.revision }}</b>
                    <pre>{{ v.config.prompt }}</pre>
                  </section>
                  <section>
                    <b>当前编辑区</b>
                    <pre>{{ draft.config.prompt }}</pre>
                  </section>
                </div>
                <details>
                  <summary>完整配置</summary>
                  <pre>{{ JSON.stringify(v.config, null, 2) }}</pre>
                </details>
                <button v-if="permitted" class="link" :disabled="busy" @click="restore(v)">
                  恢复到编辑区
                </button>
              </details></PagedList
            >
          </details>
          <section class="stack" v-if="kind === 'app' && tab === '调用与密钥'">
            <p v-if="!live">应用发布生效后可查看调用示例并生成密钥。</p>
            <template v-else>
              <h2>调用说明 · 生效版 v{{ live.revision }}</h2>
              <details v-if="live.config.pins">
                <summary>发布依赖版本</summary>
                <p v-for="(rev, id) in live.config.pins" :key="id">{{ id }} · v{{ rev }}</p>
              </details>
              <small v-else>旧版应用跟随最新依赖，重新发布后锁定。</small>
              <p>
                使用网关地址和具有 agent 权限的登录令牌，应用密钥由应用所有者生成。请通过密钥管理服务传递。
              </p>
              <pre>
POST /chat/workspace/invoke/{{ draft.id }}
Authorization: Bearer &lt;平台令牌&gt;
X-Application-Key: &lt;应用密钥&gt;
Content-Type: application/json

{"question":"输入问题"}</pre
              >
              <p>
                响应字段包括 reply、model、elapsed（毫秒）及 fallback。403 表示权限或密钥无效，404
                表示资源未发布或已停用，409 表示依赖已变更，429 表示超过限额。
              </p>
              <a href="/workspace-client.mjs" download>下载 JavaScript 调用客户端</a>
            </template>
            <div class="row" v-if="permitted && draft.mine && draft.revision">
              <button class="link" :disabled="busy" @click="checkKey">查询密钥有效期</button>
              <span role="status">{{ keyState }}</span>
              <button v-if="live" class="btn btn--ghost" :disabled="busy" @click="manageKey(false)">
                生成或轮换密钥</button
              ><button class="btn btn--ghost" :disabled="busy" @click="manageKey(true)">撤销密钥</button>
            </div>
            <template v-if="permitted && draft.mine && live">
              <small
                >每个应用仅一把密钥。绑定后仅指定用户可调用，仍需平台登录、应用访问权限及 agent 权限。</small
              >
              <div class="row">
                <label>绑定用户 ID <input v-model="member" maxlength="128" :disabled="busy" /></label>
                <button
                  class="btn btn--ghost"
                  :disabled="busy || !member.trim()"
                  @click="manageKey(false, true)"
                >
                  轮换为定向密钥
                </button>
              </div>
            </template>
            <div v-if="secret">
              <p>请立即安全保存。切换步骤或关闭显示后无法再次查看。</p>
              <code>{{ secret }}</code> <button class="link" @click="secret = ''">关闭显示</button>
            </div>
          </section>
          <div :class="{ lab: kind === 'agent' && tab === '调试效果' }">
            <aside class="box stack" v-if="kind === 'agent' && tab === '调试效果'">
              <h2>编辑区 · v{{ draft.revision }}</h2>
              <strong>{{ draft.title }}</strong>
              <p>{{ draft.config.prompt }}</p>
              <small>工具 · {{ draft.config.tool }}</small
              ><small>知识集合 · {{ draft.config.library || '未绑定' }}</small>
              <button class="link" @click="switchStep(steps[0])">调整配置</button>
            </aside>
            <div class="stack">
              <p v-if="kind === 'agent' && tab === '调试效果'" class="muted">
                {{
                  !draft.revision || dirty
                    ? '请先在基础配置中保存草稿，再测试修改。'
                    : '测试会读取服务器最新保存版。运行发布版使用当前生效的配置，可能与草稿不同。两种方式均可能产生费用。'
                }}
              </p>
              <template
                v-if="
                  permitted &&
                  ((kind === 'agent' && tab === '调试效果') || kind === 'prompt') &&
                  draft.revision
                "
              >
                <div class="row" v-if="kind === 'prompt' && draft.mine">
                  <select v-model.number="sample" aria-label="比较基准版本">
                    <option :value="0">先加载版本历史，再选择基准</option>
                    <option
                      v-for="v in versions.filter((v) => v.revision !== draft?.revision)"
                      :key="v.revision"
                      :value="v.revision"
                    >
                      v{{ v.revision }}
                    </option>
                  </select>
                  <button
                    class="btn btn--ghost"
                    :disabled="!sample || !question.trim() || busy || dirty"
                    @click="act('compare')"
                  >
                    与本版比较（调用两次）
                  </button>
                </div>
                <textarea
                  class="form-control"
                  :disabled="busy"
                  aria-label="本次测试问题"
                  v-model="question"
                  maxlength="4000"
                  placeholder="本次测试问题"
                />
                <div class="row">
                  <button
                    class="btn btn--ghost"
                    v-if="draft.mine"
                    :disabled="dirty || busy || !question.trim()"
                    @click="act('test')"
                  >
                    测试已保存版本</button
                  ><button
                    class="btn btn--primary"
                    :disabled="busy || !question.trim() || (guided && (!live || dirty))"
                    @click="act('run')"
                  >
                    运行发布版
                  </button>
                </div></template
              >
              <template v-if="!guided || tab === '调试效果'">
                <p v-if="output && runs[0]?.inputQuestion">
                  {{ runs[0].label }} · 本次提问 · {{ runs[0].inputQuestion }}
                </p>
                <pre v-if="output">{{ output }}</pre>
                <details v-for="s in runs[0]?.reply.sources" :key="s.document + ':' + s.segment">
                  <summary>检索参考 · {{ s.title }} · 片段 {{ s.segment }}</summary>
                  <p>{{ s.excerpt }}</p>
                  <RouterLink :to="{ path: '/m/rag/rag.documents.list', query: { doc: s.document } }"
                    >查看文档信息</RouterLink
                  >
                </details>
              </template>
            </div>
            <aside class="stack" v-if="!guided || tab === '调试效果'">
              <template v-if="kind === 'agent'"
                ><h2>执行轨迹</h2>
                <p v-if="!runs.length">运行后显示各阶段耗时与检索命中。</p>
                <div v-for="(step, i) in runs[0]?.reply.steps" :key="i" class="line divider">
                  <b>{{ stages[step.stage] || step.stage }}</b
                  ><span>{{ step.millis }} ms {{ step.hits == null ? '' : ' · ' + step.hits + ' 条' }}</span>
                </div></template
              >
              <section class="stack" v-if="runs.length">
                <div class="line">
                  <h2>本次调试记录</h2>
                  <button class="link" @click="clearRuns">清空</button>
                </div>
                <small>仅在本页保留最近 6 次成功结果。切换配置时清空。</small>
                <details v-for="({ label, reply, inputQuestion }, i) in runs" :key="i">
                  <summary>
                    {{ label }} · {{ reply.model }} · {{ reply.elapsed }} ms
                    {{ reply.fallback ? ' · 备用模型' : '' }}
                  </summary>
                  <p v-if="inputQuestion">提问 · {{ inputQuestion }}</p>
                  <p>输入 {{ reply.input ?? '未上报' }} / 输出 {{ reply.output ?? '未上报' }} Token</p>
                  <p v-if="reply.trace">调用标识 {{ reply.trace }}</p>
                  <ol v-if="reply.steps?.length">
                    <li v-for="step in reply.steps" :key="step.stage">
                      {{ stages[step.stage] || step.stage }} · {{ step.millis }} ms
                      <span v-if="step.hits != null"> · {{ step.hits }} 条片段</span>
                    </li>
                  </ol>
                  <pre>{{ reply.reply }}</pre>
                </details>
              </section>
            </aside>
          </div>
        </template>
      </section>
    </div>
  </div>
</template>
<style scoped>
.asset-pages {
  justify-content: space-between;
  border-top: 1px solid var(--border);
  padding-block-start: var(--space-2);
}
.asset-pages button {
  min-height: var(--nav-touch-min);
}
.asset {
  display: grid;
  grid-template-rows: 1fr auto;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  min-width: 0;
  background: var(--surface);
}
.asset:focus-within,
.asset:has(.card[aria-pressed='true']) {
  border-color: var(--primary);
}
.asset .card:focus-visible {
  outline-offset: calc(-1 * var(--ring-w));
}
.asset .card {
  width: 100%;
  border: 0;
  border-radius: var(--radius) var(--radius) 0 0;
  min-width: 0;
  align-content: start;
}
.search-target {
  justify-self: start;
}
.asset .card:hover {
  background: var(--primary-soft);
}
.asset .row {
  padding: var(--space-1) var(--space-3);
  font-size: var(--fs-sm);
  gap: var(--space-1) var(--space-4);
}
.asset .row button {
  min-height: var(--unit-36);
}
@media (max-width: 640px) {
  .asset .row button {
    min-height: var(--nav-touch-min);
  }
}
.cards.compact {
  grid-template-columns: minmax(0, 1fr);
}
@media (min-width: 900px) {
  .compact .asset {
    display: flex;
    align-items: center;
  }
  .compact .card {
    flex: 1;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    border-radius: var(--radius) 0 0 var(--radius);
  }
}

.comparison {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 220px), 1fr));
  gap: 12px;
}
.comparison pre {
  white-space: pre-wrap;
}
.stack-actions {
  margin-top: 12px;
  justify-content: flex-end;
}
fieldset {
  border: 0;
  padding: 0;
  min-width: 0;
}
label,
.card {
  display: grid;
  gap: 6px;
}
.card {
  padding: var(--space-4);
  border-radius: var(--radius);
  text-align: left;
  color: var(--text);
  background: var(--surface-2);
  border: 1px solid var(--border);
  cursor: pointer;
  overflow-wrap: anywhere;
}
.card[aria-pressed='true'] {
  border-color: var(--primary);
  background: var(--primary-soft);
}
.market {
  display: flex;
  align-items: center;
}
.cards {
  display: grid;
  gap: var(--space-3);
  grid-template-columns: repeat(auto-fit, minmax(min(100%, var(--card-min)), 1fr));
}
.finder {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 10px;
}
.editor {
  scroll-margin: 14px;
}
.editor fieldset {
  margin-top: 0;
}
.extras {
  padding: 14px;
  border-radius: 10px;
  background: var(--surface-2);
}
.extras label {
  margin-top: 12px;
}
summary {
  cursor: pointer;
  font-weight: 550;
}
.steps {
  display: flex;
  gap: 4px;
  border-bottom: 1px solid var(--border);
}
.steps button {
  flex: 1;
  padding: 12px 2px;
  background: none;
  font: inherit;
  color: var(--text-muted);
  border: 0;
  border-bottom: 2px solid transparent;
  cursor: pointer;
}
.steps button[aria-pressed='true'] {
  border-color: currentColor;
  color: var(--primary);
  font-weight: 600;
}
.steps span {
  display: inline-block;
  margin-right: 6px;
  background: var(--surface-2);
  width: 22px;
  border-radius: 50%;
}
.steps [aria-pressed='true'] span {
  background: var(--primary);
  color: white;
}
.guide {
  padding: clamp(4px, 2vw, 28px);
  text-align: center;
}
.guide svg {
  width: 46px;
  height: 46px;
  padding: 10px;
  border-radius: 14px;
  color: var(--primary);
  background: var(--primary-soft);
  margin-bottom: 12px;
}
.guide ol {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(145px, 100%), 1fr));
  text-align: left;
  gap: 12px;
  padding: 0;
  list-style-position: inside;
}
.guide li {
  padding: 14px;
  background: var(--surface-2);
  border-radius: 10px;
}
.guide li p {
  margin-top: 6px;
  color: var(--text-muted);
  font-size: 13px;
}
@media (max-width: 800px) {
  .steps button {
    font-size: 13px;
  }
  .steps span {
    display: block;
    margin: 0 auto 4px;
  }
  .editor {
    padding: 14px;
  }
}
</style>

<style scoped>
.lab {
  display: grid;
  gap: 16px;
  align-items: start;
}
.lab > * {
  min-width: 0;
}
@media (min-width: 1150px) {
  .lab {
    grid-template-columns: minmax(180px, 1fr) minmax(280px, 2fr) minmax(210px, 1fr);
  }
}
</style>
