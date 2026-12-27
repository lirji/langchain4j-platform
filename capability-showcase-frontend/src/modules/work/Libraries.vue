<script setup lang="ts">
import { useSearchTarget } from './searchTarget'
import PendingSearch from './PendingSearch.vue'
import PageHeading from '../_shared/PageHeading.vue'
import { usePendingChanges, useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import PagedList from '../_shared/PagedList.vue'
import { usePageSize } from './preferences'
import AssetFilters from './AssetFilters.vue'
import { onBeforeRouteLeave, useRoute } from 'vue-router'
import { useWorkspacePermissions } from './permissions'
const { can, deniedScope } = useWorkspacePermissions()
const route = useRoute()

const pageSize = usePageSize(),
  scopeFilter = ref(''),
  sortOrder = ref('updated')
import RetrievalFeedback from './RetrievalFeedback.vue'
import ReleaseImpact from './ReleaseImpact.vue'
import { computed, nextTick, ref, watch } from 'vue'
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
// 租户运营权限与当前集合的维护权分开判断，共享集合仍允许检索和反馈。
const editable = computed(() => !!current.value?.mine && can('ingest'))
const listing = ref(true)
const section = ref('集合设置')
const savedTitle = ref('')
async function openCollection(item?: Asset) {
  if (
    busy.value ||
    (!item && !can('ingest')) ||
    (hasChanges() && !(await ask('切换集合将清除未保存的名称和勾选，确认继续？', '放弃修改并切换')))
  )
    return
  select(item)
  listing.value = false
  section.value = '集合设置'
  if (!docs.data.value && !docs.busy.value) void docs.load()
}
import { knowledgeDate } from '../rag/knowledgePresentation'
import Drawer from './Drawer.vue'
import type { DocumentInfo } from '../../types/knowledge'
const preview = ref<DocumentInfo>()
const snippetQuery = ref('')
const snippets = useRead(async (ctx) => {
  const id = preview.value?.docId
  if (!id) return []
  const result = await governanceJson<{ hits: Hit[] }>('/rag/query', ctx, 'POST', {
    query: snippetQuery.value.trim(),
    documentIds: [id],
    topK: 5,
    minScore: 0,
  })
  if (preview.value?.docId !== id) return []
  return result.hits.filter((h) => h.docId === id && h.visibility !== 'public').slice(0, 5)
}, false)
watch(preview, (d) => {
  snippetQuery.value = d?.displayName ?? ''
  snippets.reset()
})
async function showSnippets() {
  if (!snippetQuery.value.trim() || snippets.busy.value) return
  if (await ask('将对当前文档执行检索，可能产生向量模型费用。仅显示有权访问的命中片段。', '开始检索'))
    void snippets.load()
}
const filter = ref(String(route.query.term || '')),
  applied = ref(filter.value.trim())
const libs = useRead((ctx) =>
  list(
    'library',
    ctx,
    offset.value,
    applied.value,
    false,
    pageSize.value + 1,
    scopeFilter.value,
    sortOrder.value,
  ),
)
const matches = computed(() => (libs.data.value || []).slice(0, pageSize.value))
const docSize = usePageSize()
const docs = useRead((ctx) => listDocumentsPaged('tenant', page.value, docSize.value, ctx, term.value), false)
function findLibraries() {
  applied.value = filter.value.trim()
  turn(0)
}
const { target, missing: targetMissing } = useSearchTarget(
  route, applied, () => libs.data.value ? matches.value : undefined, (value) => {
    listing.value = true
    filter.value = value
    scopeFilter.value = ''
    sortOrder.value = 'updated'
    findLibraries()
  },
)
function resetFilters() {
  scopeFilter.value = ''
  sortOrder.value = 'updated'
  filter.value = ''
  findLibraries()
}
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
import FolderTree from './FolderTree.vue'
import { submitFeedback } from '../../api/knowledgeOperations'
const capture = ref(false)
// 同一集合内连续调整检索参数时，沿用最近一次未命中反馈的提交编号。
type Receipt = { question: string; key: string; state: 'sending' | 'sent' | 'unknown'; error?: string }
const receipt = ref<Receipt>()
const showReceipt = ref(false)
async function recordMiss(entry: Receipt, signal: AbortSignal) {
  entry.state = 'sending'
  try {
    await submitFeedback(
      {
        question: entry.question,
        reason: 'NO_ANSWER',
        comment: '集合检索未命中',
        documentId: null,
        idempotencyKey: entry.key,
      },
      session.runContext(signal),
    )
    if (signal.aborted) return
    entry.state = 'sent'
  } catch (e) {
    if (signal.aborted) return
    entry.state = 'unknown'
    entry.error = humanizeError(e)
  }
}
async function retryMiss() {
  if (busy.value || !showReceipt.value || receipt.value?.state !== 'unknown') return
  busy.value = true
  try {
    await recordMiss(receipt.value, request.fresh().signal)
  } finally {
    busy.value = false
  }
}
const checks = ref(0),
  counts = ref<Record<string, number>>({})
const health = computed(() => {
  const items = docs.data.value?.items || []
  return items.flatMap((d) => {
    const notes = []
    if (!d.sizeBytes || !d.segmentCount) notes.push('空内容或无分段')
    if (
      items.some((a) => a.docId !== d.docId && a.sizeBytes === d.sizeBytes && a.displayName === d.displayName)
    )
      notes.push('本页同名同大小，待核查')
    if (Date.now() - Date.parse(d.uploadedAt) > 180 * 86400000) notes.push('超过 180 天，建议复核')
    if (checks.value >= 3 && ids.value.includes(d.docId) && !counts.value[d.docId])
      notes.push('本轮 ' + checks.value + ' 次均未召回')
    return notes.length ? [{ 文档: d.displayName, 编号: d.docId, 检查: notes.join(' · ') }] : []
  })
})
const checked = ref<string[]>([])
// 只缓存仍勾选的名称，换页或读取失败时也能核对同名文档。
const names = ref(new Map<string, string>())
watch([checked, docs.data], ([selection, data]) => {
  const pageNames = new Map(data?.items.map((d) => [d.docId, d.displayName]))
  names.value = new Map(selection.map((id) => [id, pageNames.get(id) || names.value.get(id) || id]))
})
const selectionList = ref<HTMLUListElement>()
const documentSearch = ref<HTMLInputElement>()
async function uncheck(id: string) {
  const index = checked.value.indexOf(id)
  if (busy.value || index < 0) return
  checked.value = checked.value.filter((key) => key !== id)
  await nextTick()
  const buttons = selectionList.value?.querySelectorAll('button')
  const next = buttons?.[index] ?? buttons?.[index - 1] ?? documentSearch.value
  next?.focus()
}
function hasChanges() {
  return !!current.value && (current.value.title !== savedTitle.value || checked.value.length > 0)
}
usePendingChanges(hasChanges)
onBeforeRouteLeave(() => !hasChanges() || ask('离开将清除未保存的名称和文档勾选，确认继续？', '放弃修改并离开'))
const changes = computed(() => ({
  add: checked.value.filter((id) => !ids.value.includes(id)).length,
  remove: checked.value.filter((id) => ids.value.includes(id)).length,
}))
const query = ref(''),
  a = ref(3),
  b = ref(8),
  threshold = ref(0)
const review = ref<{ question: string; documents: { id: string; name: string }[] }>()
const results = ref<Record<string, unknown>[]>([])
const comparison = ref('')
watch([query, a, b, threshold], () => {
  showReceipt.value = false
  results.value = []
  review.value = undefined
  comparison.value = ''
})
function select(item?: Asset, remaining: string[] = []) {
  capture.value = false
  receipt.value = undefined
  showReceipt.value = false
  checks.value = 0
  counts.value = {}
  if (current.value?.id !== item?.id) query.value = ''
  comparison.value = ''
  savedTitle.value = item?.title ?? ''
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
  snapshots.reset()
  checked.value = remaining
  msg.value = ''
  results.value = []
  review.value = undefined
}
function resetSearch() {
  text.value = ''
  browse(1, true)
}
function browse(n: number, search = false) {
  if (search && term.value !== text.value.trim()) {
    term.value = text.value.trim()
    checked.value = []
  }
  page.value = n
  void docs.load()
}
function turn(n: number) {
  offset.value = n
  void libs.load()
}
async function move(keys: string[], folder: string, tags: string) {
  const collection = current.value
  if (!collection || !collection.mine || !can('ingest') || busy.value) return
  const message = [
    '将 ' + keys.length + ' 份已选文档移至「' + (folder || '根目录') + '」。',
    tags ? '替换标签为「' + tags + '」。' : '清除这些文档的原有标签。',
    '同时保存集合名称「' + collection.title + '」到草稿。',
  ].join('\n')
  if (!(await ask(message, '移动并保存')) || current.value !== collection) return
  await update('DRAFT', '', Object.fromEntries(keys.map((id) => [id, { folder, tags }])))
}
async function update(state: string, action: 'add' | 'remove' | '' = '', moved?: Asset['config']['locations']) {
  const v = current.value
  if (!v || busy.value || !v.mine || !can('ingest')) return
  const selection = checked.value
  const members = new Set(ids.value)
  const targets = new Set(selection.filter((id) => action && members.has(id) === (action === 'remove')))
  if (action && !targets.size) return
  const values = action === 'remove'
    ? ids.value.filter((id) => !targets.has(id))
    : [...ids.value, ...targets]
  const remaining = selection.filter((id) => !targets.has(id))
  if (values.length > 500) {
    msg.value = '每个集合最多 500 份文档'
    return
  }
  if (state === 'TEAM' || state === 'OFF' || action === 'remove') {
    const operation = action ? (action === 'add' ? '加入' : '移出') + ' ' + targets.size + ' 份文档。' : ''
    const pending = remaining.length ? '另有 ' + remaining.length + ' 份勾选不处理，保存后保留。' : ''
    const message = '确认更新「' + v.title + '」？' + operation + pending +
      '更新后共 ' + values.length + ' 份文档，发布范围为' + states[state] + '。'
    const label = action === 'remove' ? '移出文档' : state === 'TEAM' ? '共享给团队' : '停用集合'
    if (!(await ask(message, label))) return
    if (busy.value || current.value !== v || checked.value !== selection || !can('ingest')) return
  }
  busy.value = true
  msg.value = ''
  const { signal } = request.fresh()
  try {
    const locations = Object.fromEntries(
      Object.entries({ ...v.config.locations, ...moved }).filter(([id]) => values.includes(id)),
    )
    const saved = await save(
      { ...v, config: { documents: values, ...(Object.keys(locations).length ? { locations } : {}) } },
      state,
      session.runContext(signal),
    )
    if (signal.aborted) return
    // 搜索期间用户可能已清空勾选，不从旧请求恢复选择。
    select(saved, checked.value === selection && saved.id === v.id ? remaining : [])
    msg.value = '已保存 v' + saved.revision + (checked.value.length ? '，保留 ' + checked.value.length + ' 份未处理的勾选' : '')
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
  if (busy.value || !ids.value.length || !query.value.trim()) return
  const { signal } = request.fresh()
  busy.value = true
  comparison.value = ''
  results.value = []
  review.value = undefined
  showReceipt.value = false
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
    checks.value++
    for (const id of unique.keys()) counts.value[id] = (counts.value[id] || 0) + 1
    if (!hits.length && capture.value) {
      showReceipt.value = true
      if (receipt.value?.question !== question) {
        receipt.value = { question, key: requestUuid(), state: 'sending' }
        await recordMiss(receipt.value, signal)
        if (signal.aborted) return
      }
    } else {
      review.value = { question, documents: Array.from(unique, ([id, name]) => ({ id, name })) }
    }
    comparison.value = hits.length
      ? '候选覆盖 ' +
        unique.size +
        ' / ' +
        ids.value.length +
        ' 份文档，A、B 合计 ' +
        results.value.length +
        ' 条片段（可重复）。'
      : '集合内无授权命中，请核对入库状态、文档权限和问题表述。'
  } catch (e) {
    if (!signal.aborted) comparison.value = humanizeError(e)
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
    <Drawer v-if="preview" title="文档预览" @close="preview = undefined"
      ><div class="stack">
        <h2>{{ preview.displayName }}</h2>
        <p>v{{ preview.version }} · {{ preview.contentType }} · {{ preview.segmentCount }} 个片段</p>
        <p>上传时间 {{ knowledgeDate(preview.uploadedAt) }} 北京时间</p>
        <p>文档 ID · {{ preview.docId }}</p>
        <p class="muted">输入关键词预览最多 5 条授权片段，按相关度排序。</p>
        <form class="row toolbar" @submit.prevent="showSnippets">
          <input
            v-model="snippetQuery"
            aria-label="预览关键词"
            required
            maxlength="256"
            :disabled="snippets.busy.value"
            @input="snippets.reset"
          /><button class="btn btn--primary" :disabled="snippets.busy.value">检索预览</button>
        </form>
        <p class="problem" v-if="snippets.error.value">{{ snippets.error.value }}</p>
        <p v-if="snippets.busy.value" class="skeleton">正在检索…</p>
        <p v-else-if="snippets.data.value?.length === 0">未找到可见片段，请调整关键词或检查版本与权限。</p>
        <article v-for="(h, i) in snippets.data.value" :key="i" class="divider">
          <small>片段 {{ i + 1 }} · 相关度 {{ h.score }}</small>
          <pre>{{ h.text }}</pre>
        </article>
      </div></Drawer
    >
    <PageHeading icon="rag" title="知识库管理" :hint="can('ingest')
      ? '将相关文档整理为集合，测试检索效果后再共享给团队。'
      : '可浏览和检索集合。新建集合、维护文档和知识审核需要知识入库权限（ingest）。'">
      <div class="row">
        <RouterLink v-if="!deniedScope('/work/review')" to="/work/review">文档版本对比与回滚</RouterLink
        ><RouterLink to="/m/rag/rag.documents.list">文档管理</RouterLink
        ><RouterLink v-if="can('ingest')" to="/m/rag/rag.upload.file">上传文档</RouterLink>
        <RouterLink v-if="!can('ingest')" to="/work/access">查看本人权限</RouterLink>
        <button class="link" v-if="current" :disabled="busy" @click="listing = !listing">
          {{ listing ? '返回当前集合' : '返回集合列表' }}
        </button>
        <button v-if="can('ingest')" class="btn btn--primary" :disabled="busy" @click="openCollection()">
          新建集合
        </button>
      </div>
    </PageHeading>
    <section v-show="listing" class="box stack">
      <div class="line">
        <h2>文档集合</h2>
        <button class="link" :disabled="libs.busy.value" @click="libs.load">刷新</button>
      </div>
      <form class="row toolbar" @submit.prevent="findLibraries">
        <input
          v-model="filter"
          type="search"
          aria-label="跨页搜索集合"
          placeholder="按集合名称跨页搜索"
          maxlength="120"
        />
        <button class="btn btn--ghost">查询</button
        ><button type="button" class="link" @click="resetFilters">重置</button>
      </form>
      <PendingSearch :draft="filter" :applied="applied" />
      <AssetFilters
        v-model:state="scopeFilter"
        v-model:sort="sortOrder"
        v-model:size="pageSize"
        @change="turn(0)"
      />
      <p v-if="targetMissing" class="muted" role="status">本页未找到所选集合，请核对名称和访问权限。</p>
      <p v-if="libs.busy.value" role="status">正在读取集合…</p>
      <p v-else-if="libs.error.value" class="problem" role="alert">
        第 {{ offset / pageSize + 1 }} 页集合加载失败。{{ libs.error.value }}
        <button class="link" @click="libs.load">重试本页</button>
      </p>
      <p v-else-if="!matches.length && !targetMissing" class="muted">
        {{
          offset
            ? '本页已没有集合，请返回上一页。'
            : applied || scopeFilter
              ? '没有匹配的集合，请调整筛选词。'
              : !can('ingest')
                ? '暂无可查看的集合，请联系维护者共享。'
                : '还没有集合。点击「新建集合」，命名后从下方选择文档。'
        }}
      </p>
      <div v-else-if="matches.length" class="scroll" tabindex="0" aria-label="集合列表">
        <table class="actions">
          <thead>
            <tr>
              <th>集合名称</th>
              <th>发布范围</th>
              <th>版本</th>
              <th>文档数</th>
              <th>权限</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="l in matches" :key="l.id">
              <td data-label="集合名称">
                {{ l.title }} <span v-if="target === l.id" class="state">搜索目标</span>
              </td>
              <td data-label="发布范围">{{ states[l.state] }}</td>
              <td data-label="版本">v{{ l.revision }}</td>
              <td data-label="文档数">{{ l.config.documents?.length || 0 }}</td>
              <td data-label="权限">{{ l.mine && can('ingest') ? '可维护' : '只读' }}</td>
              <td data-label="操作">
                <button
                  class="link"
                  :aria-label="'打开集合 ' + l.title + (target === l.id ? '，搜索目标' : '')"
                  :disabled="busy"
                  @click="openCollection(l)"
                >
                  打开
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="offset || (libs.data.value?.length ?? 0) > pageSize" class="row">
        <button
          :disabled="!offset || libs.busy.value"
          class="btn btn--ghost"
          @click="turn(offset - pageSize)"
        >
          上一页
        </button>
        第 {{ offset / pageSize + 1 }} 页
        <button
          :disabled="(libs.data.value?.length ?? 0) <= pageSize"
          class="btn btn--ghost"
          @click="turn(offset + pageSize)"
        >
          下一页
        </button>
      </div>
      <p class="muted">集合只引用原文档。共享后，成员仍只能检索有权查看的内容。维护集合需要文档入库权限。</p>
    </section>
    <div v-if="current" v-show="!listing" class="collection-detail">
      <h2>{{ current.title || '未命名集合' }} · {{ ids.length }} 份文档</h2>
      <p class="muted">
        {{ states[current.state] }} · <template v-if="current.mine">本人创建 · </template>
        {{ current.revision ? '最近更新 ' + knowledgeDate(current.createdAt) + ' 北京时间' : '尚未保存' }}
        <template v-if="editable"> · 已选 {{ checked.length }} 份</template>
        <template v-else> · 只读</template>
      </p>
      <nav class="work-tabs" aria-label="集合视图">
        <button
          v-for="name in ['集合设置', '文档维护', '检索对比', '运营与权限']"
          :key="name"
          :aria-pressed="section === name"
          @click="section = name"
        >
          {{ name === '文档维护' && !editable ? '文档浏览' : name }}
        </button>
      </nav>
      <section class="box stack" v-if="section === '运营与权限'">
        <h2>集合使用范围</h2>
        <p>
          当前版本引用
          {{ ids.length }} 份文档。成员需要同时具备集合访问权和原文档读取权。集合共享不会扩大文档权限。
        </p>
        <ReleaseImpact v-if="current.mine && current.revision" :id="current.id" />
        <h2>租户知识运营</h2>
        <p class="muted">以下入口按租户和当前账号权限展示，未限定为本集合。</p>
        <div class="row">
          <RouterLink v-if="!deniedScope('/work/sources')" to="/work/sources">数据源同步</RouterLink
          ><RouterLink to="/m/rag/rag.ingestions.get">入库进度</RouterLink
          ><RouterLink v-if="!deniedScope('/work/review')" to="/work/review">审核与版本</RouterLink
          ><RouterLink v-if="!deniedScope('/work/quality')" to="/work/quality">质量评测</RouterLink
          ><RouterLink to="/work/access">我的权限</RouterLink>
        </div>
      </section>
      <p v-if="msg" role="status">{{ msg }}</p>
      <section v-show="section === '集合设置'" class="box stack">
        <div class="line">
          <h2>{{ current.revision ? '集合设置' : '新建集合' }}</h2>
          <span class="muted">{{ editable ? '可维护' : '只读' }}</span>
        </div>
        <div class="row">
          <input
            aria-label="集合名称"
            placeholder="集合名称"
            maxlength="120"
            v-model="current.title"
            :disabled="busy || !editable"
          />
          <span>{{ ids.length }} / 500 份 · v{{ current.revision }}</span>
          <template v-if="editable"
            ><button
              v-for="state in ['PERSONAL', 'TEAM', 'OFF']"
              :key="state"
              class="btn btn--ghost"
              :disabled="busy || !current.title.trim()"
              @click="update(state)"
            >
              {{ state === 'PERSONAL' ? '保存为个人集合' : state === 'TEAM' ? '共享给团队' : '停用集合' }}
            </button></template
          >
        </div>
        <ReleaseImpact
          v-if="editable && current.revision"
          :key="current.id + current.revision"
          :id="current.id"
        />
        <details v-if="current.mine && current.revision">
          <summary>集合版本差异</summary>
          <div class="version-tools">
            <button type="button" class="link" :disabled="snapshots.busy.value" @click="loadVersions">
              {{ snapshots.busy.value ? '正在读取版本…' : '读取最近 30 版' }}
            </button>
            <small role="status">当前版本 v{{ current.revision }}</small>
          </div>
          <p class="problem" role="alert" v-if="snapshots.error.value">{{ snapshots.error.value }}</p>
          <p v-else-if="snapshots.data.value?.length === 0" class="muted" role="status">暂无可见的历史版本。</p>
          <label v-else-if="snapshots.data.value?.[0]?.id === current.id" class="version-select"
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
              <PagedList :rows="changes ?? []" label="文档变更" v-slot="{ items: subset }"
                ><p v-for="id in subset" :key="id">{{ id }}</p></PagedList
              >
            </details>
          </div>
        </details>
      </section>
      <section v-show="section === '文档维护'" class="box stack">
        <p v-if="!current.title.trim()" class="muted">请先在集合设置填写名称，再批量加入文档。</p>
        <div class="line">
          <h2>{{ editable ? '选择文档' : '浏览租户文档' }}</h2>
          <span v-if="editable" class="muted">租户文档 · 已选 {{ checked.length }} 份</span>
        </div>
        <FolderTree :key="current.id + ':' + current.revision" :asset="current" :busy="busy" @move="move" />
        <details v-if="docs.data.value">
          <summary>本页质量检查 · {{ health.length }} 份待核查</summary>
          <p>同名同大小仅提示疑似重复，超过 180 天建议人工复核。低命中按本次集合检索样本计算。</p>
          <ResultTable v-if="health.length" :rows="health" />
        </details>
        <form class="row" @submit.prevent="browse(1, true)">
          <input
            v-model="text"
            ref="documentSearch"
            aria-label="搜索租户文档"
            maxlength="128"
            type="search"
            placeholder="名称、分类或 ID"
          /><button class="btn btn--ghost">检索文档</button>
          <template v-if="editable"
            ><button
              type="button"
              class="link"
              :disabled="busy || !docs.data.value?.items.length"
              @click="
                checked = [...new Set([...checked, ...(docs.data.value?.items.map((d) => d.docId) || [])])]
              "
            >
              全选本页</button
            ><button type="button" class="link" :disabled="busy" @click="checked = []">清空跨页选择</button>
            <button
              type="button"
              v-for="(count, action) in changes"
              :key="action"
              class="btn btn--ghost"
              :disabled="busy || !count || !current.title.trim()"
              @click="update(current.revision ? current.state : 'PERSONAL', action)"
            >
              {{ action === 'add' ? '批量加入' : '批量移出' }} ({{ count }})
            </button></template
          >
        </form>
        <details v-if="checked.length && editable">
          <summary>核对跨页选择 · 可加入 {{ changes.add }} 份，可移出 {{ changes.remove }} 份</summary>
          <p class="muted">每次只处理所选操作对应的文档，其余勾选会保留。移出集合不会删除原文档。</p>
          <ul ref="selectionList" class="selection-list" aria-label="已勾选文档">
            <li class="line" v-for="id in checked" :key="id">
              <span>{{ ids.includes(id) ? '可移出' : '可加入' }} · {{ names.get(id) }} · {{ id }}</span>
              <button
                type="button"
                class="link"
                :disabled="busy"
                :aria-label="'取消勾选 ' + names.get(id) + ' ' + id"
                @click="uncheck(id)"
              >取消勾选</button>
            </li>
          </ul>
        </details>
        <PendingSearch :draft="text" :applied="term" :clears-selection="checked.length > 0" />
        <p class="problem" v-if="docs.error.value" role="alert">
          第 {{ page }} 页文档加载失败。{{ docs.error.value }}
          <button class="link" @click="docs.load">重试本页</button>
        </p>

        <p v-else-if="docs.busy.value" role="status">正在读取文档…</p>
        <p v-else-if="page > 1 && !docs.data.value?.items.length" role="status">
          本页已没有文档，请返回上一页。
        </p>
        <div v-else-if="!docs.data.value?.items.length" class="row">
          <span>{{ term ? '没有匹配的文档' : editable ? '暂无可选文档' : '暂无可见文档' }}</span>
          <button v-if="term" class="link" @click="resetSearch">重置搜索</button>
          <RouterLink v-else-if="can('ingest')" to="/m/rag/rag.upload.file">上传第一份文档 →</RouterLink>
        </div>
        <div v-else class="scroll" tabindex="0" role="region" :aria-label="editable ? '可选文档' : '租户文档'">
          <table>
            <thead>
              <tr>
                <th>文档名称</th>
                <th>预览</th>
                <th>类目</th>
                <th>版本</th>
                <th>集合状态</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="d in docs.data.value.items" :key="d.docId">
                <td>
                  <label
                    ><input
                      v-if="editable"
                      type="checkbox"
                      :disabled="busy"
                      v-model="checked"
                      :value="d.docId"
                    />
                    {{ d.displayName }}</label
                  >
                </td>
                <td><button class="link" @click="preview = d">预览</button></td>
                <td>{{ d.category || '未分类' }}</td>
                <td>v{{ d.version }}</td>
                <td>{{ ids.includes(d.docId) ? '已加入' : '未加入' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="page > 1 || (docs.data.value?.totalPages || 0) > 1" class="row">
          <button class="link" :disabled="docs.busy.value || page <= 1" @click="browse(page - 1)">上一页</button>
          <span role="status">
            第 {{ page }} 页<template v-if="(docs.data.value?.totalPages || 0) >= page">，共 {{ docs.data.value?.totalPages }} 页</template>
          </span>
          <button
            class="link"
            :disabled="docs.busy.value || page >= (docs.data.value?.totalPages || 1)"
            @click="browse(page + 1)"
          >
            下一页
          </button>
        </div>
      </section>
      <section v-show="section === '检索对比'" class="box stack">
        <label
          ><input
            type="checkbox"
            v-model="capture"
            :disabled="busy"
          />自动将本集合未命中问题发送到租户反馈收件箱，请勿输入敏感信息</label
        >
        <div class="line">
          <h2>检索对比</h2>
          <RouterLink to="/m/rag/rag.query">常规知识检索 →</RouterLink>
        </div>
        <p class="muted" v-if="!ids.length">{{ editable ? '请先将文档加入集合，再输入问题测试检索效果。' : '集合中暂无文档，请联系维护者添加后再试。' }}</p>
        <template v-else>
          <p>
            仅检索「{{ current.title }}」中的 {{ ids.length }} 份文档。最多取 50 条候选片段，方案 A
            按顺序取前几条，方案 B 先按最低分筛选。
          </p>
          <form class="row" @submit.prevent="compare">
            <input
              aria-label="测试问题"
              class="question"
              v-model="query"
              maxlength="2000"
              :disabled="busy"
              required
              placeholder="测试问题"
            /><label
              >A 条数
              <input type="number" required :disabled="busy" min="1" max="50" v-model.number="a" /></label
            ><label
              >B 条数
              <input type="number" required :disabled="busy" min="1" max="50" v-model.number="b" /></label
            ><label
              >B 最低分
              <input
                type="number"
                required
                :disabled="busy"
                min="0"
                max="1"
                step="0.01"
                v-model.number="threshold" /></label
            ><button class="btn btn--primary" :disabled="busy || !ids.length || !query.trim()">运行对比</button>
          </form>
          <p v-if="comparison" role="status">{{ comparison }}</p>
          <div v-if="showReceipt && receipt" class="divider">
            <p>反馈问题 · {{ receipt.question }}</p>
            <p v-if="receipt.state === 'sending'" role="status">正在提交未命中反馈…</p>
            <p v-else-if="receipt.state === 'sent'" role="status">未命中问题已进入反馈收件箱。</p>
            <template v-else>
              <p class="problem" role="alert">自动记录未确认。{{ receipt.error }}</p>
              <p class="muted">重试沿用原提交编号，不会重新检索。</p>
              <button type="button" class="btn btn--ghost" :disabled="busy" @click="retryMiss">
                仅重试反馈
              </button>
            </template>
          </div>
          <ResultTable v-if="results.length" :rows="results" />
          <RetrievalFeedback v-if="review" v-bind="review"
        /></template>
      </section>
    </div>
  </div>
</template>

<style scoped>
.collection-detail {
  margin-top: var(--space-4);
}
@media (max-width: 640px) {
  .collection-detail .work-tabs {
    column-gap: var(--space-2);
    justify-content: space-between;
  }
}
.selection-list {
  margin: var(--space-2) 0;
  padding: 0;
  max-height: 40vh;
  overflow: auto;
}
.selection-list .line {
  border-bottom: 1px solid var(--border);
  gap: var(--space-1) var(--space-3);
  padding: var(--space-2);
}
.work .question {
  width: 100%;
}
.work a.btn--primary {
  color: white;
}
.work td:first-child {
  min-width: 180px;
}
.version-tools,
.version-select {
  display: flex;
  align-items: center;
  gap: var(--space-2) var(--space-4);
  flex-wrap: wrap;
  margin-block: var(--space-2);
}
.version-tools button {
  min-height: var(--unit-36);
}
.version-select select {
  min-width: 0;
  max-width: 100%;
}
</style>
