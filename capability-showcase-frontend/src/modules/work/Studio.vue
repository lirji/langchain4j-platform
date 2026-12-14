<script setup lang="ts">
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
const items = useRead((ctx) => list(props.kind, ctx, offset.value))
const routes = useRead((ctx) => list('route', ctx), props.kind === 'agent')
const libraries = useRead((ctx) => list('library', ctx), props.kind === 'agent')
const draft = ref<Asset>(),
  versions = ref<Asset[]>([]),
  dirty = ref(false),
  busy = ref(false)
const question = ref(''),
  note = ref(''),
  error = ref(''),
  output = ref(''),
  search = ref('')
const filtered = computed(() => items.data.value?.filter((v) => v.title.includes(search.value.trim())))
const permitted = computed(() => props.kind !== 'route' || catalog.data.value?.admin)
const valid = computed(
  () =>
    !!draft.value?.title.trim() &&
    (props.kind === 'route'
      ? draft.value.config.model && draft.value.config.provider?.trim() && draft.value.config.rpm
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
  fallback: boolean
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
    ['test', 'run', 'probe'].includes(action) &&
    !confirm('将调用真实模型，可能产生费用。已绑定的工具可能执行操作，确认继续？')
  )
    return
  const { signal } = request.fresh(),
    ctx = session.runContext(signal)
  busy.value = true
  note.value = error.value = output.value = ''
  try {
    if (action === 'history') {
      const batch = await history(v.id, ctx, versions.value.at(-1)?.revision)
      versions.value.push(...batch)
      if (!batch.length) note.value = '已到最早版本'
    } else if (states[action]) {
      const updated = await save(v, action, ctx)
      if (signal.aborted) return
      draft.value = updated
      dirty.value = false
      versions.value = []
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
    <p v-else class="muted">配置模型、知识集合和工具。草稿只对自己可见；共享前请检查提示词，不要填写凭据。</p>
    <p
      v-if="catalog.error.value || items.error.value || routes.error.value || libraries.error.value"
      class="problem"
    >
      {{ catalog.error.value || items.error.value || routes.error.value || libraries.error.value }}
    </p>
    <div class="columns">
      <section class="box stack">
        <div class="line">
          <button v-if="permitted" class="btn btn--primary" :disabled="busy" @click="choose()">新建</button
          ><span v-else>管理员可维护</span><button class="link" @click="items.load">刷新</button>
        </div>
        <input type="search" v-model="search" placeholder="筛选本页" />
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
            <template v-else>
              <label
                >目标提示词<textarea
                  class="form-control"
                  v-model="draft.config.prompt"
                  rows="6"
                  maxlength="8000"
                />
              </label>
              <label
                >模型路由<select v-model="draft.config.model">
                  <option value="">选择已发布的路由</option>
                  <option v-for="m in routes.data.value" :key="m.id" :value="m.id">
                    {{ m.title }} · {{ states[m.state] }}
                  </option>
                </select></label
              >
              <label
                >知识集合<select v-model="draft.config.library">
                  <option value="">不使用知识库</option>
                  <option v-for="m in libraries.data.value" :key="m.id" :value="m.id">
                    {{ m.title }} · {{ states[m.state] }}
                  </option>
                </select></label
              >
              <label
                >工具<select v-model="draft.config.tool">
                  <option value="none">不使用工具</option>
                  <option value="clock">北京时间</option>
                  <option value="mcp" :disabled="!catalog.data.value?.mcp">
                    MCP 工具组{{ catalog.data.value?.mcp ? '' : '（服务未启用）' }}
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
                :disabled="!valid || (!dirty && draft.state === state)"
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
          <details v-for="v in versions" :key="v.revision">
            <summary>v{{ v.revision }} · {{ states[v.state] }} · {{ knowledgeDate(v.createdAt) }}</summary>
            <pre>{{ JSON.stringify(v.config, null, 2) }}</pre>
            <button class="link" :disabled="busy" @click="restore(v)">恢复到编辑区</button>
          </details>
          <template v-if="kind === 'agent' && draft.revision">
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
        </template>
      </section>
    </div>
  </div>
</template>
<style scoped>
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
