<script setup lang="ts">
import { usePendingChanges, useConfirmation } from './confirmation'
const ask = useConfirmation()
import PageHeading from '../_shared/PageHeading.vue'
import PagedList from '../_shared/PagedList.vue'
import { pageSize } from '../_shared/pagination'
import { computed, ref } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import { requestUuid } from '../../utils/requestUuid'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { useCatalogStore } from '../../stores/catalog'
import { useAbortable } from '../../composables/useAbortable'
import { governanceJson } from '../../api/governanceTransport'
import { ApiError, humanizeError } from '../../api/errors'
import { executionGate } from '../../utils/gate'
import { runCapability } from '../../api/client'
import { useRead, rows } from './read'
import { knowledgeDate } from '../rag/knowledgePresentation'

const modes: Record<string, string> = {
  'agent.run': '同步问答',
  'agent.run.async': '异步任务',
  'agent.dag.plan-run': '自动规划',
  'agent.analyst.run': '数据分析',
}
interface Version {
  id: string
  revision: number
  name: string
  prompt: string
  capability: string
  published: boolean
  createdAt: number
}
const base = '/chat/agent-templates'
const session = useSessionStore()
const catalog = useCatalogStore()
const allowed = session.credentialMode !== 'bearer' || useAuthStore().hasScope('agent')
const offset = ref(0)
const list = useRead((ctx) => rows<Version>(base + '?offset=' + offset.value, ctx), allowed)
const draft = ref<Version>()
const dirty = ref(false)
const versions = ref<Version[]>([])
const error = ref('')
const note = ref('')
const question = ref('')
const busy = ref(false)
const output = ref('')
const task = ref('')
const request = useAbortable()
const path = computed(() => base + '/' + draft.value?.id)
const valid = computed(() => !!draft.value?.name.trim() && !!draft.value?.prompt.trim())
usePendingChanges(() => dirty.value || busy.value)
function canLeave() {
  if (busy.value) return ask('离开后未保存的内容将丢失，已发起的操作可能仍会完成。确认离开？', '仍然离开')
  return !dirty.value || ask('离开后未保存的内容将丢失。确认离开？', '放弃修改')
}
onBeforeRouteLeave(canLeave)
async function select(v?: Version) {
  if (!(await canLeave())) return
  draft.value = v
    ? { ...v }
    : {
        id: requestUuid(),
        revision: 0,
        name: '',
        prompt: '',
        capability: 'agent.run',
        published: false,
        createdAt: 0,
      }
  versions.value = []
  dirty.value = false
  error.value = note.value = output.value = task.value = question.value = ''
}
async function restore(v: Version) {
  if (!draft.value || !(await canLeave())) return
  Object.assign(draft.value, { name: v.name, prompt: v.prompt, capability: v.capability })
  dirty.value = true
  note.value = '已载入 v' + v.revision + '，保存或发布后将生成新版本。'
}
async function act(action: 'history' | 'save' | 'publish' | 'test' | 'run') {
  const v = draft.value
  if (!v || busy.value) return
  if (action === 'publish' && !(await ask('将「' + v.name + '」发布为本人使用的版本？', '发布个人版'))) return
  busy.value = true
  error.value = note.value = output.value = task.value = ''
  const { signal } = request.fresh()
  const ctx = session.runContext(signal)
  try {
    if (action === 'history') {
      const before = versions.value.at(-1)?.revision
      const page = await rows<Version>(path.value + (before ? '?before=' + before : ''), ctx)
      versions.value = versions.value.concat(page)
      if (!page.length) note.value = '已到最早版本'
    } else if (action === 'save' || action === 'publish') {
      const saved = await governanceJson<Version>(path.value, ctx, 'PUT', {
        expected: v.revision,
        name: v.name,
        prompt: v.prompt,
        capability: v.capability,
        publish: action === 'publish',
      })
      if (signal.aborted) return
      if (saved?.id !== v.id || saved.revision !== v.revision + 1)
        throw new Error('未确认保存结果，请刷新核对')
      draft.value = saved
      dirty.value = false
      versions.value = []
      note.value = saved.published ? '已发布给本人使用' : '已保存草稿，发布版本未改变'
      offset.value = 0
      void list.load()
    } else {
      const chosen = action === 'test' ? v : await governanceJson<Version>(path.value + '/published', ctx)
      if (signal.aborted) return
      const cap = catalog.capabilityById(chosen.capability)
      if (!cap || !Object.hasOwn(modes, chosen.capability)) throw new Error('执行模式当前不可用')
      const gate = executionGate(cap, session.permissionContext())
      if (!gate.allowed) throw new Error(gate.reason)
      const res = await runCapability(
        cap,
        { goal: [chosen.prompt, question.value.trim()].filter(Boolean).join('\n\n') },
        ctx,
      )
      const data = res.data as { taskId?: string; answer?: string; result?: unknown } | null
      note.value = action === 'test' ? '已运行当前编辑内容' : '已运行发布版 v' + chosen.revision
      task.value = data?.taskId || ''
      output.value =
        data?.answer || (typeof data?.result === 'string' ? data.result : JSON.stringify(data ?? res.text))
    }
  } catch (e) {
    if (signal.aborted) return
    error.value =
      e instanceof ApiError && e.status === 409
        ? '版本已变化。编辑内容已保留，请刷新列表后核对。'
        : e instanceof ApiError && e.status === 404 && action === 'run'
          ? '尚未发布，请先发布或使用调试。'
          : humanizeError(e)
  } finally {
    busy.value = false
  }
}
function turnPage(delta: number) {
  offset.value += delta
  void list.load()
}
</script>
<template>
  <div class="work">
    <PageHeading
      icon="agent"
      title="我的智能体"
      hint="个人目标模板 · 提示词作为用户目标前缀，沿用平台模型和当前账号工具权限。"
    >
      <RouterLink to="/m/agent">高级编排与调试 →</RouterLink>
    </PageHeading>
    <p v-if="!allowed" class="problem">当前账号缺少 agent 权限</p>
    <div v-else class="studio">
      <section class="box">
        <div class="line">
          <h2>个人模板</h2>
          <button class="link" :disabled="busy || list.busy.value" @click="list.load">
            {{ list.error.value ? '重试模板列表' : '刷新' }}
          </button>
          <button
            class="btn btn--primary"
            :disabled="busy || list.busy.value || !!list.error.value"
            @click="select()"
          >
            新建
          </button>
        </div>
        <p v-if="list.error.value" class="problem" role="alert">
          个人模板加载失败。{{ list.error.value }}
        </p>
        <p v-else-if="!list.data.value?.length" class="empty">
          {{ list.busy.value ? '加载中…' : '本页暂无个人模板' }}
        </p>
        <div class="stack">
          <button
            v-for="item in list.data.value?.slice(0, pageSize)"
            :key="item.id"
            :disabled="busy"
            class="item"
            :aria-pressed="draft?.id === item.id"
            @click="select(item)"
          >
            <strong>{{ item.name }}</strong
            ><br /><small
              >{{ modes[item.capability] }} · v{{ item.revision }}
              {{ item.published ? '已发布' : '草稿' }}</small
            >
          </button>
          <div class="line" v-if="offset || (list.data.value?.length ?? 0) > pageSize">
            <button
              class="btn btn--ghost"
              :disabled="!offset || list.busy.value"
              @click="turnPage(-pageSize)"
            >
              上一页
            </button>
            第 {{ offset / pageSize + 1 }} 页
            <button
              class="btn btn--ghost"
              :disabled="(list.data.value?.length ?? 0) <= pageSize"
              @click="turnPage(pageSize)"
            >
              下一页
            </button>
          </div>
        </div>
      </section>
      <section v-if="draft || list.data.value" class="box">
        <p v-if="!draft" class="empty">
          {{ list.data.value?.length ? '选择已有模板，或新建智能体并设置目标。' : '点击「新建」设置智能体目标。' }}
        </p>
        <template v-else>
          <h2>
            {{ draft.revision ? '编辑模板 · v' + draft.revision : '新建智能体'
            }}{{ dirty ? ' · 未保存' : '' }}
          </h2>
          <fieldset class="stack" :disabled="busy">
            <label>名称<input v-model="draft.name" maxlength="80" @input="dirty = true" /></label>
            <label
              >执行模式<select v-model="draft.capability" @change="dirty = true">
                <option v-for="(label, id) in modes" :key="id" :value="id">{{ label }}</option>
              </select></label
            >
            <label
              >目标提示词<textarea
                class="form-control"
                v-model="draft.prompt"
                rows="5"
                maxlength="8000"
                placeholder="描述任务、约束和输出格式。请勿保存凭据。"
                @input="dirty = true"
              />
            </label>
            <div class="row">
              <button class="btn btn--primary" :disabled="!valid || !dirty" @click="act('save')">
                保存草稿
              </button>
              <button
                class="btn btn--ghost"
                :disabled="!valid || (draft.published && !dirty)"
                @click="act('publish')"
              >
                发布给本人
              </button>
              <button v-if="draft.revision" class="link" @click="act('history')">
                {{ versions.length ? '更早版本' : '版本历史' }}
              </button>
            </div>
            <PagedList :rows="versions ?? []" label="模板版本" v-slot="{ items: subset }"
              ><div v-for="v in subset" :key="v.revision" class="divider">
                <div class="line">
                  <span
                    >v{{ v.revision }} {{ v.published ? '已发布' : '草稿' }} ·
                    {{ knowledgeDate(v.createdAt) }} 北京时间</span
                  >
                  <button class="link" @click="restore(v)">恢复到编辑区</button>
                </div>
                <details>
                  <summary>{{ v.name }} · {{ modes[v.capability] }}</summary>
                  <pre>{{ v.prompt }}</pre>
                </details>
              </div></PagedList
            >
            <label class="divider"
              >本次输入（不保存）<textarea
                class="form-control"
                rows="2"
                v-model="question"
                maxlength="4000"
              />
            </label>
            <small>调试和运行都会实际请求模型，可能产生费用。</small>
            <div class="row">
              <button class="btn btn--ghost" :disabled="!valid" @click="act('test')">调试当前内容</button>
              <button class="btn btn--primary" :disabled="!draft.revision" @click="act('run')">
                运行发布版
              </button>
            </div>
          </fieldset>
          <p v-if="busy" role="status">正在处理…</p>
          <p class="problem" v-if="error" role="alert">{{ error }}</p>
          <p v-if="note" role="status">{{ note }}</p>
          <RouterLink v-if="task" :to="{ path: '/m/agent/agent.tasks.stream', query: { taskId: task } }"
            >查看任务 {{ task }}</RouterLink
          >
          <pre v-if="output">{{ output }}</pre>
        </template>
      </section>
    </div>
  </div>
</template>
<style scoped>
.studio {
  display: grid;
  grid-template-columns: minmax(var(--column-text), 1fr) minmax(0, 2fr);
  gap: var(--space-4);
  align-items: start;
}
.item {
  background: var(--surface-2);
  color: var(--text);
  font: inherit;
  text-align: left;
  padding: var(--work-group-gap);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  cursor: pointer;
  overflow-wrap: anywhere;
}
.item[aria-pressed='true'] {
  background: var(--primary-soft);
  border-color: var(--primary);
}
fieldset {
  min-width: 0;
  border: 0;
  padding: 0;
}
label {
  display: grid;
  gap: var(--unit-6);
}
@media (max-width: 820px) {
  .studio {
    display: block;
  }
}
</style>
