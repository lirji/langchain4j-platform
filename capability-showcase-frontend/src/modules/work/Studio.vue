<script setup lang="ts">
import ReleaseImpact from './ReleaseImpact.vue'
import AssetPicker from './AssetPicker.vue'
import { computed, ref } from 'vue'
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
const term = ref('')
const market = ref(false)
const items = useRead((ctx) => list(props.kind, ctx, offset.value, term.value, market.value))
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
  search = ref('')
const filtered = items.data
const permitted = computed(() => props.kind !== 'route' || catalog.data.value?.admin)
const valid = computed(
  () =>
    !!draft.value?.title.trim() &&
    (props.kind === 'route'
      ? draft.value.config.model && draft.value.config.provider?.trim() && draft.value.config.rpm
      : props.kind === 'app'
        ? draft.value.config.model
        : draft.value.config.prompt?.trim() && draft.value.config.model),
)
function leave() {
  return !(busy.value || dirty.value) || confirm('有未保存内容或请求正在处理，仍要离开？')
}
onBeforeRouteLeave(leave)
function choose(v?: Asset) {
  if (!leave()) return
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
}
function restore(v: Asset) {
  if (!draft.value || !leave()) return
  draft.value.config = JSON.parse(JSON.stringify(v.config))
  draft.value.title = v.title
  dirty.value = true
  note.value = '已载入 v' + v.revision + '，保存后生成新版本'
}
function turn(n: number) {
  offset.value = n
  void items.load()
}
interface Reply {
  reply: string
  model: string
  elapsed: number
  input?: number
  output?: number
  trace?: string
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
const runs = ref<{ label: string; reply: Reply }[]>([])
function remember(label: string, reply: Reply) {
  runs.value = [{ label, reply }, ...runs.value].slice(0, 6)
}
function usePrompt(item: Asset) {
  if (draft.value) {
    draft.value.config.prompt = item.config.prompt
    dirty.value = true
  }
}
async function manageKey(revoke: boolean, bound = false) {
  const user = member.value.trim()
  if (bound && !user) return
  const v = draft.value
  if (
    !v ||
    busy.value ||
    !confirm(
      revoke
        ? '撤销当前应用密钥？'
        : (bound ? '仅允许用户 ' + user + ' 调用？' : '生成不限定用户的密钥？') +
            '旧密钥立即失效，新密钥仅显示一次。',
    )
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
  if (!v || busy.value) return
  if (
    ['TEAM', 'PERSONAL', 'OFF'].includes(action) &&
    !confirm('确认将「' + v.title + '」更新至' + states[action] + '？共享会公开当前配置及提示词给租户成员。')
  )
    return
  if (
    ['test', 'run', 'probe', 'compare'].includes(action) &&
    !confirm('将调用真实模型，可能产生费用。已绑定的工具可能执行操作，确认继续？')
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
      versions.value = []
      market.value = false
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
      remember(probing ? '模型探测' : action === 'run' ? '发布版' : '保存版 v' + v.revision, answer)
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
    <header class="line">
      <h1>{{ title }}</h1>
      <RouterLink v-if="kind === 'agent'" to="/work/models">管理模型路由 →</RouterLink>
    </header>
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
    <p v-else class="muted">配置模型、知识集合和工具。草稿只对自己可见；共享前请检查提示词，不要填写凭据。</p>
    <p v-if="catalog.error.value || items.error.value || plugins.error.value" class="problem">
      {{ catalog.error.value || items.error.value || plugins.error.value }}
    </p>
    <div class="columns">
      <section class="box stack">
        <div class="line">
          <button v-if="permitted" class="btn btn--primary" :disabled="busy" @click="choose()">新建</button
          ><span v-else>管理员可维护</span><button class="link" @click="items.load">刷新</button>
        </div>
        <input
          type="search"
          v-model="search"
          maxlength="120"
          placeholder="按名称跨页搜索"
          @keydown.enter.prevent="searchAll"
        /><button class="link" @click="searchAll">搜索全部</button>
        <label v-if="kind === 'app'"
          ><input type="checkbox" v-model="market" @change="turn(0)" /> 应用市场 · 仅看生效发布版</label
        >
        <button
          class="card"
          v-for="v in filtered"
          :key="v.id"
          :aria-pressed="v.id === draft?.id"
          :disabled="busy"
          @click="choose(v)"
        >
          <b>{{ v.title }}</b
          ><small>v{{ v.revision }} · {{ states[v.state] }} · {{ v.mine ? '本人' : '来自组织' }}</small>
        </button>
        <p v-if="!filtered?.length" class="muted">
          {{ items.busy.value ? '正在加载…' : '本页暂无匹配配置' }}
        </p>
        <div class="row">
          <button class="link" :disabled="offset === 0" @click="turn(offset - 50)">上一页</button
          ><button class="link" :disabled="items.data.value?.length !== 50" @click="turn(offset + 50)">
            下一页
          </button>
        </div>
      </section>
      <section class="box stack">
        <p v-if="!draft" class="empty">选择已有配置或新建{{ title }}。</p>
        <template v-else>
          <h2>{{ draft.title || '新建配置' }} · v{{ draft.revision }}{{ dirty ? ' · 未保存' : '' }}</h2>
          <fieldset
            :disabled="busy || !draft.mine || !permitted"
            class="stack"
            @input="dirty = true"
            @change="dirty = true"
          >
            <label>名称<input maxlength="120" v-model="draft.title" /></label>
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
              <AssetPicker
                v-if="kind === 'agent'"
                kind="prompt"
                label="从 Prompt 中心复制"
                empty="选择模板"
                @pick="usePrompt"
              />
              <label
                >目标提示词<textarea
                  class="form-control"
                  v-model="draft.config.prompt"
                  rows="6"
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
            </template>
            <div class="row" v-if="draft.mine && permitted">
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
          <div class="row">
            <button class="link" v-if="draft.mine && draft.revision" :disabled="busy" @click="act('history')">
              {{ versions.length ? '更早版本' : '版本历史' }}
            </button>
            <button v-if="kind === 'route' && permitted" class="link" :disabled="busy" @click="act('probe')">
              探测主模型
            </button>
          </div>
          <ReleaseImpact
            v-if="draft.mine && draft.revision && ['agent', 'route'].includes(kind)"
            :key="draft.id + draft.revision"
            :id="draft.id"
          />
          <details v-for="v in versions" :key="v.revision">
            <summary>v{{ v.revision }} · {{ states[v.state] }} · {{ knowledgeDate(v.createdAt) }}</summary>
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
            <button class="link" :disabled="busy" @click="restore(v)">恢复到编辑区</button>
          </details>
          <section class="stack" v-if="kind === 'app' && draft.revision">
            <h2>调用说明</h2>
            <details v-if="draft.config.pins">
              <summary>发布依赖版本</summary>
              <p v-for="(rev, id) in draft.config.pins" :key="id">{{ id }} · v{{ rev }}</p>
            </details>
            <small v-else-if="['TEAM', 'PERSONAL'].includes(draft.state)"
              >旧版应用跟随最新依赖，重新发布后锁定。</small
            >
            <p>使用网关地址和具有 agent 权限的登录令牌，应用密钥由应用所有者生成。请通过密钥管理服务传递。</p>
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
            <div class="row" v-if="draft.mine">
              <button class="link" :disabled="busy" @click="checkKey">查询密钥有效期</button>
              <span role="status">{{ keyState }}</span>
              <button class="btn btn--ghost" :disabled="busy" @click="manageKey(false)">生成或轮换密钥</button
              ><button class="btn btn--ghost" :disabled="busy" @click="manageKey(true)">撤销密钥</button>
            </div>
            <template v-if="draft.mine">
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
              <code>{{ secret }}</code> <button class="link" @click="secret = ''">关闭显示</button>
            </div>
          </section>
          <template v-if="(kind === 'agent' || kind === 'prompt') && draft.revision">
            <div class="row" v-if="kind === 'prompt' && draft.mine">
              <select v-model.number="sample">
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
            <textarea class="form-control" v-model="question" maxlength="4000" placeholder="本次测试问题" />
            <div class="row">
              <button
                class="btn btn--ghost"
                v-if="draft.mine"
                :disabled="dirty || busy || !question.trim()"
                @click="act('test')"
              >
                测试已保存版本</button
              ><button class="btn btn--primary" :disabled="busy || !question.trim()" @click="act('run')">
                运行发布版
              </button>
            </div></template
          >
          <p class="problem" v-if="error" role="alert">{{ error }}</p>
          <p role="status">{{ busy ? '正在处理…' : note }}</p>
          <pre v-if="output">{{ output }}</pre>
          <section class="stack" v-if="runs.length">
            <div class="line">
              <h2>本次调试记录</h2>
              <button class="link" @click="clearRuns">清空</button>
            </div>
            <small>仅在本页保留最近 6 次成功结果。切换配置时清空。</small>
            <details v-for="({ label, reply }, i) in runs" :key="i">
              <summary>
                {{ label }} · {{ reply.model }} · {{ reply.elapsed }} ms
                {{ reply.fallback ? ' · 备用模型' : '' }}
              </summary>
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
        </template>
      </section>
    </div>
  </div>
</template>
<style scoped>
.comparison {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 220px), 1fr));
  gap: 12px;
}
.comparison pre {
  white-space: pre-wrap;
}
.columns {
  display: grid;
  grid-template-columns: minmax(210px, 1fr) minmax(0, 2.5fr);
  gap: 18px;
  align-items: start;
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
  padding: 14px;
  border-radius: 10px;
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
@media (max-width: 800px) {
  .columns {
    display: block;
  }
}
</style>
