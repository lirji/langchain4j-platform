<script setup lang="ts">
import RetrievalFeedback from './RetrievalFeedback.vue'
import ReleaseImpact from './ReleaseImpact.vue'
import { computed, ref } from 'vue'
import { listDocumentsPaged } from '../../api/knowledge'
import { useSessionStore } from '../../stores/session'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useAbortable } from '../../composables/useAbortable'
import { requestUuid } from '../../utils/requestUuid'
import { useRead } from './read'
import { history, list, save, type Asset, states } from './assets'
import ResultTable from '../_shared/ResultTable.vue'
const session = useSessionStore(),
  request = useAbortable()
const page = ref(1),
  offset = ref(0),
  term = ref(''),
  text = ref(''),
  current = ref<Asset>(),
  msg = ref(''),
  busy = ref(false)
const libs = useRead((ctx) => list('library', ctx, offset.value))
const docs = useRead((ctx) => listDocumentsPaged('tenant', page.value, 20, ctx, term.value))
const snapshots = useRead((ctx) => history(current.value!.id, ctx), false)
const baseline = ref(0)
const ids = computed(() => current.value?.config.documents ?? [])
const delta = computed(() => {
  const old = snapshots.data.value?.find((v) => v.revision === baseline.value && v.id === current.value?.id)
  if (!old) return
  const before = new Set(old.config.documents),
    after = new Set(ids.value)
  return {
    加入: [...after].filter((id) => !before.has(id)),
    移出: [...before].filter((id) => !after.has(id)),
  }
})
const checked = ref<string[]>([])
const query = ref(''),
  a = ref(3),
  b = ref(8),
  threshold = ref(0)
const review = ref<{ question: string; documents: { id: string; name: string }[] }>()
const results = ref<Record<string, unknown>[]>([])
function select(item?: Asset) {
  current.value = item
    ? JSON.parse(JSON.stringify(item))
    : {
        id: requestUuid(),
        kind: 'library',
        title: '',
        state: 'DRAFT',
        revision: 0,
        mine: true,
        createdAt: 0,
        config: { documents: [] },
      }
  baseline.value = 0
  snapshots.data.value = undefined
  checked.value = []
  msg.value = ''
  results.value = []
  review.value = undefined
}
function browse(n: number, search = false) {
  if (search) term.value = text.value
  page.value = n
  if (search) checked.value = []
  void docs.load()
}
function turn(n: number) {
  offset.value = n
  void libs.load()
}
async function update(state: string, action = '') {
  const v = current.value
  if (!v || busy.value || !v.mine) return
  const values =
    action === 'add'
      ? [...new Set([...ids.value, ...checked.value])]
      : action === 'remove'
        ? ids.value.filter((x) => !checked.value.includes(x))
        : ids.value
  if (values.length > 500) {
    msg.value = '每个集合最多 500 份文档'
    return
  }
  if (
    (state === 'TEAM' || state === 'OFF' || action === 'remove') &&
    !confirm(
      '确认更新「' + v.title + '」？更新后共 ' + values.length + ' 份文档，发布范围为' + states[state] + '。',
    )
  )
    return
  busy.value = true
  msg.value = ''
  const { signal } = request.fresh()
  try {
    const saved = await save({ ...v, config: { documents: values } }, state, session.runContext(signal))
    if (signal.aborted) return
    select(saved)
    msg.value = '已保存 v' + saved.revision
    void libs.load()
  } catch (e) {
    if (!signal.aborted) msg.value = humanizeError(e) + ' 请刷新核对版本。'
  } finally {
    busy.value = false
  }
}
interface Hit {
  docId: string
  visibility?: string
  displayName: string
  score: number
  text: string
}
async function compare() {
  if (busy.value || !query.value.trim()) return
  const { signal } = request.fresh()
  busy.value = true
  msg.value = ''
  results.value = []
  review.value = undefined
  const question = query.value.trim()
  try {
    const data = await governanceJson<{ hits: Hit[] }>('/rag/query', session.runContext(signal), 'POST', {
      query: question,
      topK: 50,
      documentIds: ids.value,
      minScore: 0,
    })
    if (signal.aborted) return
    const hits = data.hits.filter((h) => h.visibility !== 'public' && ids.value.includes(h.docId))
    results.value = [
      ...hits.slice(0, a.value).map((h) => ({ 方案: 'A', 文档: h.displayName, 评分: h.score, 片段: h.text })),
      ...hits
        .filter((h) => h.score >= threshold.value)
        .slice(0, b.value)
        .map((h) => ({ 方案: 'B', 文档: h.displayName, 评分: h.score, 片段: h.text })),
    ]
    const unique = new Map(hits.map((h) => [h.docId, h.displayName]))
    review.value = { question, documents: Array.from(unique, ([id, name]) => ({ id, name })) }
    msg.value = hits.length
      ? '候选覆盖 ' +
        unique.size +
        ' / ' +
        ids.value.length +
        ' 份文档，A、B 合计 ' +
        results.value.length +
        ' 条片段（可重复）。'
      : '集合内无授权命中，请核对入库状态、文档权限和问题表述。'
  } catch (e) {
    if (!signal.aborted) msg.value = humanizeError(e)
  } finally {
    busy.value = false
  }
}
function loadVersions() {
  baseline.value = 0
  void snapshots.load()
}
</script>
<template>
  <div class="work">
    <header class="line">
      <h1>知识库管理</h1>
      <RouterLink to="/work/review">文档版本对比与回滚</RouterLink>
    </header>
    <section class="box stack">
      <div class="row">
        <button class="btn btn--primary" :disabled="busy" @click="select()">新建集合</button
        ><button class="link" @click="libs.load">刷新</button>
        <button
          v-for="l in libs.data.value"
          :key="l.id"
          class="btn btn--ghost"
          :disabled="busy"
          @click="select(l)"
        >
          {{ l.title }} · {{ states[l.state] }}
        </button>
        <button v-if="offset" class="link" @click="turn(offset - 50)">上一页</button
        ><button v-if="libs.data.value?.length === 50" class="link" @click="turn(offset + 50)">下一页</button>
      </div>
      <p class="muted">
        集合按租户文档 ID 组织，加入或移出不会改动原文档。共享后仅可检索本人有权查看的内容。维护需 ingest
        权限。
      </p>
      <p class="problem" v-if="libs.error.value">{{ libs.error.value }}</p>
      <div v-if="current" class="row">
        <input
          aria-label="集合名称"
          placeholder="集合名称"
          maxlength="120"
          v-model="current.title"
          :disabled="busy || !current.mine"
        />
        <span>{{ ids.length }} / 500 份 · v{{ current.revision }}</span>
        <template v-if="current.mine"
          ><button
            v-for="state in ['PERSONAL', 'TEAM', 'OFF']"
            :key="state"
            class="btn btn--ghost"
            :disabled="busy || !current.title.trim()"
            @click="update(state)"
          >
            {{ states[state] }}
          </button></template
        >
      </div>
      <ReleaseImpact
        v-if="current?.mine && current.revision"
        :key="current.id + current.revision"
        :id="current.id"
      />
      <p role="status">{{ msg }}</p>
    </section>
    <section v-if="current" class="box stack">
      <details v-if="current.mine && current.revision">
        <summary>集合版本差异</summary>
        <button class="link" :disabled="snapshots.busy.value" @click="loadVersions">读取最近 30 版</button>
        <p class="problem" v-if="snapshots.error.value">{{ snapshots.error.value }}</p>
        <label v-if="snapshots.data.value?.[0]?.id === current.id"
          >基准版本
          <select v-model.number="baseline">
            <option :value="0">选择基准</option>
            <option v-for="v in snapshots.data.value" :key="v.revision" :value="v.revision">
              v{{ v.revision }} · {{ v.title }} · {{ states[v.state] }}
            </option>
          </select>
        </label>
        <div v-if="delta">
          <p>从 v{{ baseline }} 到 v{{ current.revision }} 的文档 ID 变化</p>
          <details v-for="(changes, label) in delta" :key="label">
            <summary>{{ label }} {{ changes.length }} 份</summary>
            <p v-for="id in changes" :key="id">{{ id }}</p>
          </details>
        </div>
      </details>
      <form class="row" @submit.prevent="browse(1, true)">
        <input v-model="text" type="search" placeholder="名称、分类或 ID" /><button class="btn btn--ghost">
          检索文档
        </button>
        <template v-if="current.mine"
          ><button
            type="button"
            class="link"
            :disabled="busy"
            @click="
              checked = [...new Set([...checked, ...(docs.data.value?.items.map((d) => d.docId) || [])])]
            "
          >
            全选本页</button
          ><button type="button" class="link" :disabled="busy" @click="checked = []">清空跨页选择</button>
          <button
            type="button"
            v-for="action in ['add', 'remove']"
            :key="action"
            class="btn btn--ghost"
            :disabled="busy || !checked.length || !current.title.trim()"
            @click="update(current.revision ? current.state : 'PERSONAL', action)"
          >
            {{ action === 'add' ? '批量加入' : '批量移出' }} ({{ checked.length }})
          </button></template
        >
      </form>
      <p class="problem" v-if="docs.error.value">{{ docs.error.value }}</p>
      <label class="line divider" v-for="d in docs.data.value?.items" :key="d.docId"
        ><span
          ><input v-if="current.mine" type="checkbox" :disabled="busy" v-model="checked" :value="d.docId" />
          {{ d.displayName }} · v{{ d.version }}</span
        ><span v-if="ids.includes(d.docId)" class="state">已加入</span></label
      >
      <div class="row">
        <button class="link" :disabled="!docs.data.value || page <= 1" @click="browse(page - 1)">
          上一页</button
        >{{ page }} / {{ docs.data.value?.totalPages
        }}<button
          class="link"
          :disabled="page >= (docs.data.value?.totalPages || 1)"
          @click="browse(page + 1)"
        >
          下一页
        </button>
      </div>
      <h2>检索对比</h2>
      <small
        >在当前集合内使用向量及已启用的关键词、Elasticsearch 和图谱检索（最多 50
        条），比较不同数量和评分阈值。</small
      >
      <form class="row" @submit.prevent="compare">
        <input v-model="query" maxlength="2000" :disabled="busy" required placeholder="测试问题" /><label
          >A 条数 <input type="number" min="1" max="50" v-model.number="a" /></label
        ><label>B 条数 <input type="number" min="1" max="50" v-model.number="b" /></label
        ><label>B 最低分 <input type="number" min="0" max="1" step="0.01" v-model.number="threshold" /></label
        ><button class="btn btn--primary" :disabled="busy || !ids.length">运行对比</button>
      </form>
      <ResultTable v-if="results.length" :rows="results" />
      <RetrievalFeedback v-if="review" v-bind="review" />
    </section>
  </div>
</template>
