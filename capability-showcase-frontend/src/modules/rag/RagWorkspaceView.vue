<script setup lang="ts">
import { useWorkspacePermissions } from '../work/permissions'
const { can: canAccess } = useWorkspacePermissions()
import PageHeading from "../_shared/PageHeading.vue"
import PendingSearch from '../work/PendingSearch.vue'
import PagedList from '../_shared/PagedList.vue'
/**
 * RAG Workspace：异步入库、任务恢复、文档与检索来源纵向工作台。
 *
 * 「文档库」：rag.documents.list 字段分列表格、详情与新版本上传；租户文件异步入库。
 * 「检索台」：rag.query 输入 → 带分数排序的结果、来源定位与解析提示。
 *   顶部横幅按后端 /rag/config.rag 动态呈现：语义就绪时展示真实 provider/模型 + 混排开关；
 *   未探测到运行时（v1 后端 / 无凭证 / 探测失败）诚实回退到"默认 HashEmbedding 降级"提示。
 * GraphRAG 子分区（rag.graph.query / entities，flag-off）：诚实锁定。
 *
 * 上传、任务、文档和检索深链使用领域视图；其他能力继续复用通用运行器。
 * 目录能力复用 executionGate + runCapability；任务与文档 API 复用当前会话凭证。
 */
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useAbortable } from '../../composables/useAbortable'
import { useCatalogStore } from '../../stores/catalog'
import { useSessionStore } from '../../stores/session'
import { runCapability } from '../../api/client'
import { executionGate } from '../../utils/gate'
import { highlightSegments } from '../../utils/highlight'
import { SHARED_KB_UI_ENABLED } from '../../config'
import { deleteDocument, fetchRagConfig, getDocument, listDocumentsPaged } from '../../api/knowledge'
import { ApiError, humanizeError, isAbortError } from '../../api/errors'
import type { DocumentInfo, IngestionJobView, KnowledgeRuntimeView, Visibility } from '../../types/knowledge'
import type { Capability } from '../../types/catalog'
import { validateParams, type FormValues } from '../../utils/validation'
import CapabilityRunner from '../../components/capability/CapabilityRunner.vue'
import ResponseViewer from '../../components/capability/ResponseViewer.vue'
import EmptyState from '../../components/common/EmptyState.vue'
import ModuleHeader from '../../components/layout/ModuleHeader.vue'
import WorkbenchSection from '../_shared/WorkbenchSection.vue'
import InfoNote from '../_shared/InfoNote.vue'
import KnowledgeOperationsPanel from './KnowledgeOperationsPanel.vue'
import KnowledgeSyncPanel from './KnowledgeSyncPanel.vue'
import RetrievalQualityPanel from './RetrievalQualityPanel.vue'
import KnowledgeIngestionPanel from './KnowledgeIngestionPanel.vue'
import KnowledgeSourceDetails from './KnowledgeSourceDetails.vue'
import KnowledgeDocumentDetails from './KnowledgeDocumentDetails.vue'
import { useKnowledgeScope } from './useKnowledgeScope'
import { useIngestionState } from './ingestionState'
import { knowledgeDate } from './knowledgePresentation'

const props = defineProps<{ moduleId: string; capId?: string }>()
const catalog = useCatalogStore()
const session = useSessionStore()
const identity = useKnowledgeScope()
const ingestion = useIngestionState()
const uploadRequested = ref(false)
const versionWarning = ref('')
const uploadAnchor = ref<HTMLElement | null>(null)
const detailAnchor = ref<HTMLElement | null>(null)
const typedDocumentId = ref('')
const SPECIALIZED_CAPS = new Set(['rag.upload.file', 'rag.ingestions.get', 'rag.query', 'rag.documents.list', 'rag.documents.get'])
const specialized = computed(() => !!props.capId && SPECIALIZED_CAPS.has(props.capId))
const PAGE_TITLES: Record<string, string> = { 'rag.upload.file': '上传文档', 'rag.ingestions.get': '入库任务', 'rag.query': '知识检索', 'rag.documents.list': '文档库', 'rag.documents.get': '文档详情' }
const PAGE_HINTS: Record<string, string> = {
  'rag.upload.file': '让企业资料成为可检索的知识。上传、查看处理结果，再核对文档内容。',
  'rag.ingestions.get': '跟踪入库进度，查看失败原因，在处理问题后恢复原任务。',
  'rag.query': '检索已发布的知识，核对命中原文、来源位置和解析提示。',
  'rag.documents.list': '浏览已发布的文档，查看详情和版本信息。',
  'rag.documents.get': '通过文档 ID 查看当前已发布版本。',
}
const showDocs = computed(() => !props.capId || props.capId === 'rag.documents.list' || props.capId === 'rag.documents.get' || !!detailDocId.value)
const hitPreview = computed(() => props.capId === 'rag.query')
const showQuery = computed(() => !props.capId || props.capId === 'rag.query')

const module = computed(() => catalog.moduleById(props.moduleId))
const focusedCap = computed(() =>
  props.capId ? (module.value?.capabilities ?? []).find((c) => c.id === props.capId) : undefined,
)

const queryCap = computed(() => catalog.capabilityById('rag.query'))
const listCap = computed(() => catalog.capabilityById('rag.documents.list'))
const getCap = computed(() => catalog.capabilityById('rag.documents.get'))
const deleteCap = computed(() => catalog.capabilityById('rag.documents.delete'))
const uploadFileCap = computed(() => catalog.capabilityById('rag.upload.file'))
const uploadJsonCap = computed(() => catalog.capabilityById('rag.upload.json'))
const obsidianCap = computed(() => catalog.capabilityById('rag.obsidian.import'))
const graphQueryCap = computed(() => catalog.capabilityById('rag.graph.query'))
const graphEntitiesCap = computed(() => catalog.capabilityById('rag.graph.entities'))

const uploadFileSharedCap = computed(() => catalog.capabilityById('rag.upload.file.shared'))
const uploadJsonSharedCap = computed(() => catalog.capabilityById('rag.upload.json.shared'))
/** 租户库入库（file/json/obsidian，需 ingest）——始终可用。 */
const tenantUploadRunners = computed<Capability[]>(() =>
  [uploadJsonCap.value, obsidianCap.value].filter((c): c is Capability => !!c),
)
/** 共享库入库（需 public-ingest）——仅在 SHARED_KB_UI 开 + 运行时 publicEnabled 时出现（sharedTabEnabled）。 */
const sharedUploadRunners = computed<Capability[]>(() =>
  sharedTabEnabled.value
    ? [uploadFileSharedCap.value, uploadJsonSharedCap.value].filter((c): c is Capability => !!c)
    : [],
)
const graphRunners = computed<Capability[]>(() =>
  [graphQueryCap.value, graphEntitiesCap.value].filter((c): c is Capability => !!c),
)
/** GraphRAG 是否未启用（issue-13）：以目录 state 为事实源，不硬编码「未启用」文案。 */
const graphOff = computed(() => graphRunners.value.some((c) => c.state === 'flag-off'))
const graphFlag = computed(
  () => graphRunners.value.find((c) => c.featureFlag)?.featureFlag ?? 'app.rag.graph.enabled',
)

function asStr(v: unknown): string | undefined {
  if (v == null) return undefined
  if (typeof v === 'string') return v.trim() ? v : undefined
  if (typeof v === 'number' || typeof v === 'boolean') return String(v)
  return undefined
}
function numOf(v: unknown): number | undefined {
  if (typeof v === 'number' && Number.isFinite(v)) return v
  if (typeof v === 'string' && v.trim() && Number.isFinite(Number(v))) return Number(v)
  return undefined
}
function firstArray(data: unknown, keys: string[]): unknown[] | null {
  if (Array.isArray(data)) return data
  if (data && typeof data === 'object') {
    const o = data as Record<string, unknown>
    for (const k of keys) if (Array.isArray(o[k])) return o[k] as unknown[]
  }
  return null
}

// ── 通用一次性调用（复用 executionGate + runCapability；可选 AbortSignal 供卸载中止）──
async function callCap(
  cap: Capability | undefined,
  values: FormValues,
  signal?: AbortSignal,
): Promise<{ data?: unknown; error?: string; aborted?: boolean }> {
  if (!cap) return { error: '能力不在目录中。' }
  const gate = executionGate(cap, { ...session.permissionContext(), confirmed: false })
  if (!gate.allowed) return { error: gate.reason ?? '当前不可执行。' }
  try {
    const res = await runCapability(cap, values, session.runContext(signal))
    return { data: res.data }
  } catch (e) {
    if (isAbortError(e) || signal?.aborted) return { aborted: true }
    return { error: humanizeError(e, cap) }
  }
}

// ── 知识运行时配置 + 可见性分区（租户库 / 共享库）──
const ragConfig = ref<KnowledgeRuntimeView | null>(null)
const visibility = ref<Visibility>('tenant')
/** 共享 tab 双控：构建开关 SHARED_KB_UI_ENABLED && 运行时 rag-config.publicEnabled。 */
const sharedTabEnabled = computed(
  () => SHARED_KB_UI_ENABLED && ragConfig.value?.publicEnabled === true,
)
/** 共享图片入库是否受支持（后端权威；false 时共享图片入口禁用 + 说明）。 */
const sharedImagesSupported = computed(() => ragConfig.value?.sharedImagesSupported === true)
/**
 * 当前 RAG 后端运行时形态（合同 v2）。为 null 时（v1 后端 / 未探测 / 探测失败）检索台横幅诚实回退到
 * "默认 HashEmbedding 降级"提示；非 null 且 semantic 时展示真实 provider / 模型 / 混排开关。
 */
const ragRuntime = computed(() => ragConfig.value?.rag ?? null)
const onOff = (v: boolean): string => (v ? '开' : '关')
/** 构建开关已开、但后端明确关闭共享分区时给出说明（区别于"未探测"）。 */
const sharedDisabledNote = computed(
  () => SHARED_KB_UI_ENABLED && ragConfig.value != null && ragConfig.value.publicEnabled === false,
)

const configAbort = useAbortable()
const docsAbort = useAbortable()
const detailAbort = useAbortable()
const deleteAbort = useAbortable()

async function probeRagConfig(): Promise<void> {
  if (!session.hasCredential) return
  const controller = configAbort.fresh()
  try {
    const result = await fetchRagConfig(session.runContext(controller.signal))
    if (controller.signal.aborted) return
    ragConfig.value = result
    catalog.applyKnowledgeRuntime(ragConfig.value)
  } catch (e) {
    if (isAbortError(e) || controller.signal.aborted) return
    ragConfig.value = null // 探测失败：共享分区保持隐藏（fail-closed）
  }
}

// ── 文档库（改用强类型 DocumentInfo，按 tab 可见性 + 分页请求）──
const docs = ref<DocumentInfo[]>([])
/** 分页：租户库 / 共享库各自一套页码；切 tab 归 1。page 1-based，total/totalPages 由服务端权威回写。 */
const PAGE_SIZE_OPTIONS = [10, 20, 50] as const
const pageSize = ref<number>(PAGE_SIZE_OPTIONS[0])
const page = ref(1)
const total = ref(0)
const totalPages = ref(1)
const docsLoaded = ref(false)
const docsBusy = ref(false)
const docsError = ref<string | null>(null)
const docsNote = ref<string | null>(null)
const pendingDelete = ref<DocumentInfo | null>(null)
const unconfirmed = ref(new Set<string>())
const deleteNotice = ref<{ id: string; error?: string; stale?: boolean } | null>(null)
const detailDocId = ref<string | null>(null)
const detailData = ref<DocumentInfo | null>(null)
const detailVisibility = ref<Visibility>('tenant')
const detailBusy = ref(false)
const detailError = ref<string | null>(null)
// 查看详情与删除可以并行，读取完成不能解除写入中的保护。
const deleting = ref<{ id: string; visibility: Visibility } | null>(null)
function deletingDocument(id: string, scope: Visibility) {
  return deleting.value?.id === id && deleting.value.visibility === scope
}
function loadingDocument(id: string, scope: Visibility) {
  return detailBusy.value && detailDocId.value === id && detailVisibility.value === scope
}
// 乱序保护：快速切换 tab / 连点详情时，慢请求后到不得覆盖新结果（否则会把共享文档误标成租户，或详情张冠李戴）。
let docsSeq = 0
let detailSeq = 0

function fmtBytes(n: number): string {
  if (!Number.isFinite(n) || n < 0) return '未提供'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / 1024 / 1024).toFixed(1)} MB`
}
function fmtDate(iso: string): string {
  return knowledgeDate(iso)
}

const searchText = ref('')
const keyword = ref('')
async function searchDocuments(value: string) {
  keyword.value = searchText.value = value.trim()
  page.value = 1
  pendingDelete.value = null
  docs.value = []
  total.value = 0
  totalPages.value = 1
  docsLoaded.value = false
  await loadDocs()
}

async function loadDocs(): Promise<void> {
  if (!session.hasCredential) return
  // 确认仅属于当前列表快照。同一 ID 刷新后可能已换版。
  pendingDelete.value = null
  const my = ++docsSeq
  const reqVis = visibility.value // 与本次请求绑定的可见性
  docsBusy.value = true
  docsError.value = null
  docsNote.value = null
  try {
    const result = await listDocumentsPaged(
      reqVis,
      page.value,
      pageSize.value,
      session.runContext(docsAbort.fresh().signal),
      keyword.value,
    )
    if (my !== docsSeq) return // 已被更新的请求取代 → 丢弃陈旧结果，绝不覆盖新 tab
    if (!Array.isArray(result?.items) || !Number.isInteger(result.page) || result.page < 1 ||
        !Number.isSafeInteger(result.total) || result.total < result.items.length ||
        !Number.isInteger(result.totalPages) || result.totalPages < 0 ||
        result.page > Math.max(1, result.totalPages) ||
        result.items.some(row => !row?.docId) || new Set(result.items.map(row => row.docId)).size !== result.items.length) {
      throw new Error('文档列表格式异常，请重新加载。')
    }
    unconfirmed.value.clear()
    if (!deleting.value) deleteNotice.value = null
    docs.value = result.items
    page.value = result.page // 服务端 clamp 后回写（如删到末页越界会被拉回最后一页）
    total.value = result.total
    totalPages.value = result.totalPages
    docsLoaded.value = true
    if (!result.total) {
      docsNote.value =
        keyword.value ? '没有匹配的文档，请修改搜索词或重置。' :
        reqVis === 'public' ? '共享知识库暂无文档。' : '当前租户下暂无文档。上传后可在此管理与检索。'
    }
  } catch (e) {
    if (my !== docsSeq || isAbortError(e)) return
    docsError.value = humanizeError(e)
    docsLoaded.value = true
  } finally {
    if (my === docsSeq) docsBusy.value = false
  }
}

/** 翻页：clamp 到 [1, totalPages] 后按新页重拉；忙时忽略、同页不重复请求。 */
async function goToPage(target: number): Promise<void> {
  const next = Math.min(Math.max(target, 1), totalPages.value)
  if (next === page.value || docsBusy.value) return
  page.value = next
  pendingDelete.value = null
  await loadDocs()
}

/** 改每页条数：归第 1 页后重拉（总页数随之变化，回第 1 页最直观）。 */
async function changePageSize(size: number): Promise<void> {
  if (size === pageSize.value) return
  pageSize.value = size
  page.value = 1
  pendingDelete.value = null
  await loadDocs()
}

/** 切换可见性 tab：清空当前列表/详情、页码归 1，并按新 tab 重新拉取。 */
async function switchTab(v: Visibility): Promise<void> {
  if (v === visibility.value) return
  resetDetail()
  visibility.value = v
  unconfirmed.value.clear()
  deleteNotice.value = null
  docs.value = []
  page.value = 1
  total.value = 0
  totalPages.value = 1
  docsLoaded.value = false
  pendingDelete.value = null
  await loadDocs()
}

let hitTrigger: HTMLElement | null = null
function resetDetail() {
  detailSeq++
  detailAbort.abort()
  detailBusy.value = false
  detailError.value = null
  detailDocId.value = null
  detailData.value = null
  hitTrigger = null
}
async function returnToHit() {
  const trigger = hitTrigger
  resetDetail()
  await nextTick()
  if (trigger?.isConnected) trigger.focus()
  else queryInput.value?.focus()
}

async function viewDetail(docId: string, vis?: Visibility): Promise<void> {
  const reqVis = vis ?? visibility.value
  if (!docId || !session.hasCredential || loadingDocument(docId, reqVis) || deletingDocument(docId, reqVis)) return
  const my = ++detailSeq
  detailVisibility.value = reqVis
  detailDocId.value = docId
  detailData.value = null
  detailError.value = null
  detailBusy.value = true
  if (hitPreview.value) {
    void nextTick(() => {
      if (my === detailSeq) detailAnchor.value?.focus()
    })
  }
  try {
    const data = await getDocument(docId, reqVis, session.runContext(detailAbort.fresh().signal))
    if (my !== detailSeq) return // 已被更新的详情请求取代 → 丢弃，避免张冠李戴
    if (!data?.docId || data.docId !== docId) {
      detailError.value = data?.docId ? '返回的文档 ID 不匹配，已停止展示。' : '未收到有效的文档详情。'
      return
    }
    detailData.value = data
  } catch (e) {
    if (my !== detailSeq || isAbortError(e)) return
    detailError.value = humanizeError(e)
  } finally {
    if (my === detailSeq) {
      detailBusy.value = false
      await nextTick()
      if (my === detailSeq) detailAnchor.value?.scrollIntoView?.({ block: 'nearest' })
    }
  }
}

const canDelete = computed(() => canAccess(visibility.value === 'public' ? 'public-ingest' : 'ingest'))
async function confirmDelete(row: DocumentInfo): Promise<void> {
  if (deleting.value || docsBusy.value || !canDelete.value || unconfirmed.value.has(row.docId) ||
      pendingDelete.value !== row || !docs.value.includes(row)) return
  const docId = row.docId
  const controller = deleteAbort.fresh()
  const requestIdentity = identity.value
  const requestedVisibility = visibility.value
  deleting.value = { id: docId, visibility: requestedVisibility }
  deleteNotice.value = null
  try {
    // 删共享需 public-ingest（后端 403 兜底并翻译为人话）。
    await deleteDocument(row, requestedVisibility, session.runContext(controller.signal))
    if (controller.signal.aborted || requestIdentity !== identity.value || requestedVisibility !== visibility.value) return
    if (detailDocId.value === docId && detailVisibility.value === requestedVisibility) {
      resetDetail()
    }
    deleteNotice.value = { id: docId }
    await loadDocs()
  } catch (e) {
    if (isAbortError(e) || controller.signal.aborted || requestIdentity !== identity.value || requestedVisibility !== visibility.value) return
    unconfirmed.value.add(docId)
    deleteNotice.value = { id: docId, error: humanizeError(e), stale: e instanceof ApiError && e.status === 412 }
  } finally {
    if (!controller.signal.aborted && requestIdentity === identity.value) {
      deleting.value = null
      pendingDelete.value = null
    }
  }
}

function onUploaded(): void {
  // 入库成功后刷新文档库（若已填凭证）；回到第 1 页——新文档按上传时间降序排在最前，便于立即看到。
  if (session.hasCredential) {
    page.value = 1
    void loadDocs()
  }
}

function onReady(): void {
  if (visibility.value === 'tenant') onUploaded()
}
async function newVersion(document: DocumentInfo) {
  if (!canAccess('ingest')) return
  versionWarning.value = ingestion.newDocument(document)
    ? ''
    : '有尚未确认的上传，请先到文档入库确认原提交结果。'
  uploadRequested.value = true
  await nextTick()
  uploadAnchor.value?.scrollIntoView?.({ block: 'start' })
}
function openIngestedDocument(document: Pick<IngestionJobView, 'documentId'>) { void viewDetail(document.documentId, 'tenant') }

// 启动时探测 rag 配置；凭证到位后再探一次（登录/填 Key 后共享分区才能出现）。
onMounted(() => {
  void probeRagConfig()
})

// ── 检索台 ──
interface Hit {
  score?: number
  docId?: string
  category?: string
  text?: string
  displayName?: string
  version?: string
  index?: string
  source?: string
  sourceMetadata?: unknown
  /** 服务端权威 visibility（KnowledgeHit.visibility）；前端不靠 docId/名称推断。 */
  visibility?: Visibility
  raw: unknown
}
const queryInput = ref<HTMLTextAreaElement>()
const query = ref('')
/** 提交时的查询快照（issue-12）：命中高亮只跟随本批结果对应的查询，请求期间改输入不影响已回结果。 */
const submittedQuery = ref('')
const submittedOptions = ref('')
const optionSummary = computed(() =>
  [category.value.trim() || '全部类目', topK.value ? '最多 ' + topK.value + ' 条' : '默认条数',
    minScore.value === null || String(minScore.value) === '' ? '默认最低分' : '最低分 ' + minScore.value].join(' · '),
)
const topK = ref<number | null>(5)
const minScore = ref<number | null>(null)
const category = ref('')
const searchBusy = ref(false)
const searchError = ref<string | null>(null)
const searchResult = ref<unknown>(null)
const searched = ref(false)
// 检索请求的 AbortController：新检索中止旧请求，组件卸载自动中止（issue-15）。
const searchAbort = useAbortable()

const searchValues = computed<FormValues>(() => {
  const v: FormValues = { query: query.value }
  if (topK.value != null) v.topK = topK.value
  if (minScore.value != null) v.minScore = minScore.value
  if (category.value.trim()) v.category = category.value.trim()
  return v
})
/** 与通用表单同一套 ParamSpec 校验（issue-08 / P0）。 */
const searchFieldErrors = computed(() =>
  queryCap.value ? validateParams(queryCap.value.params, searchValues.value) : {},
)
const topKError = computed(() => searchFieldErrors.value.topK ?? null)
const minScoreError = computed(() => searchFieldErrors.value.minScore ?? null)

const queryGate = computed(() => {
  if (!queryCap.value) return { allowed: false, reason: '未找到检索能力。' }
  return executionGate(queryCap.value, { ...session.permissionContext() })
})
const canSearch = computed(
  () =>
    queryGate.value.allowed &&
    !searchBusy.value &&
    query.value.trim().length > 0 &&
    !topKError.value &&
    !minScoreError.value,
)

function parseHits(data: unknown): Hit[] | null {
  const arr = firstArray(data, ['results', 'matches', 'hits', 'documents', 'items', 'data'])
  if (!arr) return null
  return arr
    .map((item): Hit => {
      if (item && typeof item === 'object') {
        const o = item as Record<string, unknown>
        return {
          score: numOf(o.score) ?? numOf(o.relevance) ?? numOf(o.similarity),
          docId: asStr(o.docId) ?? asStr(o.documentId) ?? asStr(o.id),
          category: asStr(o.category),
          text: asStr(o.text) ?? asStr(o.content) ?? asStr(o.snippet) ?? asStr(o.chunk),
          displayName: asStr(o.displayName), version: asStr(o.version), index: asStr(o.index),
          source: asStr(o.source), sourceMetadata: o.sourceMetadata,
          visibility: o.visibility === 'public' || o.visibility === 'tenant' ? o.visibility : undefined,
          raw: item,
        }
      }
      return { text: String(item), raw: item }
    })
    .sort((a, b) => (b.score ?? -Infinity) - (a.score ?? -Infinity))
}

const hits = computed(() => parseHits(searchResult.value))
const searchFallback = computed(() => searchResult.value != null && !hits.value)

function fmtScore(s?: number): string {
  return s == null ? '—' : s.toFixed(3)
}
function segmentsFor(text: string): { text: string; hit: boolean }[] {
  // 用提交快照高亮（issue-12）：结果与其对应查询绑定，请求期间编辑输入不改变已回结果的高亮。
  return highlightSegments(text, submittedQuery.value)
}

import { submitFeedback } from '../../api/knowledgeOperations'
import { requestUuid } from '../../utils/requestUuid'

type MissReceipt = {
  question: string
  key: string
  state: 'sending' | 'unknown' | 'sent'
  error?: string
}
const collectMiss = ref(false)
const missNote = ref('')
const feedbackScope = useAbortable()
const receipts = ref(new Map<string, MissReceipt>())
const currentFeedback = ref('')
const retriedFeedback = ref('')
const visibleReceipts = computed(() =>
  [...receipts.value.values()].filter((entry) =>
    entry.state !== 'sent' || entry.question === currentFeedback.value || entry.question === retriedFeedback.value,
  ),
)

// 写入与检索独立。仅切换身份或卸载时取消在途反馈，重试复用原编号和问题。
async function sendMiss(entry: MissReceipt, retry = false) {
  if (entry.state !== 'unknown') return
  if (retry) retriedFeedback.value = entry.question
  entry.state = 'sending'
  const { signal } = feedbackScope.controller.value ?? feedbackScope.fresh()
  try {
    await submitFeedback({
      question: entry.question,
      reason: 'NO_ANSWER',
      comment: '知识检索未命中',
      documentId: null,
      idempotencyKey: entry.key,
    }, session.runContext(signal))
    if (signal.aborted) return
    entry.state = 'sent'
    // 只在当前页面记住最近的成功提交，未确认的记录仍可单独核对。
    const sent = [...receipts.value.values()].filter((item) => item.state === 'sent')
    if (sent.length > 20) {
      const oldest = sent.find((item) =>
        item !== entry && item.question !== currentFeedback.value && item.question !== retriedFeedback.value,
      )
      if (oldest) receipts.value.delete(oldest.question)
    }
  } catch (e) {
    if (signal.aborted) return
    entry.state = 'unknown'
    entry.error = humanizeError(e)
  }
}

function recordMiss(question: string) {
  if (question.length > 2000) {
    missNote.value = '问题超出反馈长度限制，请手动摘录。'
    return
  }
  currentFeedback.value = question
  if (receipts.value.has(question)) return
  receipts.value.set(question, { question, key: requestUuid(), state: 'unknown' })
  void sendMiss(receipts.value.get(question)!)
}

async function runSearch(): Promise<void> {
  if (!canSearch.value) return
  if (hitPreview.value) resetDetail()
  const trimmed = query.value.trim()
  const collect = collectMiss.value
  currentFeedback.value = ''
  retriedFeedback.value = ''
  missNote.value = ''
  submittedQuery.value = trimmed
  submittedOptions.value = optionSummary.value
  searched.value = false
  searchBusy.value = true
  searchError.value = null
  searchResult.value = null
  const values: FormValues = { query: trimmed }
  if (topK.value != null) values.topK = topK.value
  if (minScore.value != null) values.minScore = minScore.value
  if (category.value.trim()) values.category = category.value.trim()
  // fresh()：新检索中止上一次仍在途的检索；组件卸载时 useAbortable 自动中止（issue-15）。
  const controller = searchAbort.fresh()
  const { data, error, aborted } = await callCap(queryCap.value, values, controller.signal)
  if (aborted || controller.signal.aborted) return
  searchBusy.value = false
  searched.value = true
  if (error) {
    searchError.value = error
    return
  }
  searchResult.value = data ?? null
  if (collect && hits.value?.length === 0) recordMiss(trimmed)
}

function cancelSearch(): void {
  searchAbort.abort()
  searchBusy.value = false
}

function openHit(h: Hit, event: MouseEvent): void {
  if (!h.docId) return
  if (hitPreview.value) hitTrigger = event.currentTarget as HTMLElement
  void viewDetail(h.docId, h.visibility)
}

const ingestScopeHint = computed(() => {
  const scopes = uploadFileCap.value?.requiredScopes ?? []
  return scopes.length ? scopes.join(' / ') : 'ingest'
})
watch(identity, () => {
  feedbackScope.abort()
  receipts.value.clear()
  currentFeedback.value = ''
  retriedFeedback.value = ''
  collectMiss.value = false
  missNote.value = ''
  configAbort.abort(); docsAbort.abort(); resetDetail(); deleteAbort.abort(); searchAbort.abort()
  docsSeq += 1
  ragConfig.value = null; docs.value = []; docsLoaded.value = false; docsBusy.value = false
  docsError.value = null; docsNote.value = null
  deleting.value = null; pendingDelete.value = null; deleteNotice.value = null
  unconfirmed.value.clear()
  page.value = 1; total.value = 0; totalPages.value = 1; visibility.value = 'tenant'
  keyword.value = ''; searchText.value = ''; category.value = ''; submittedOptions.value = ''
  query.value = ''; submittedQuery.value = ''; searchResult.value = null; searchError.value = null
  searchBusy.value = false; searched.value = false; typedDocumentId.value = ''; uploadRequested.value = false
  versionWarning.value = ''
  if (session.hasCredential) void probeRagConfig()
}, { flush: 'sync' })
watch(() => props.capId, () => {
  resetDetail()
  uploadRequested.value = false
  versionWarning.value = ''
})
// 仅进入文档列表时自动加载，身份切换后沿用清空和中止机制。
watch([() => props.capId, identity], ([cap]) => {
  if (cap === 'rag.documents.list' && session.hasCredential) void loadDocs()
}, { immediate: true })
import {inject} from 'vue'
import {routeLocationKey} from 'vue-router'
const currentRoute=inject(routeLocationKey,null)
watch([()=>currentRoute?.query.doc,()=>props.capId,identity],([id,cap])=>{
 if(session.hasCredential && cap==='rag.documents.list' && typeof id==='string' && id.length<=200 && id && id!=='.'&&id!=='..')void viewDetail(id,'tenant')
},{immediate:true})
// 异步文件入口固定当前租户；共享文件由独立兼容入口承载，不随文档列表 tab 改变。
</script>

<template>
  <EmptyState
    v-if="!module"
    variant="error"
    title="模块不存在"
    :description="`未找到模块「${moduleId}」。`"
  />

  <CapabilityRunner v-else-if="capId && focusedCap && !specialized" :key="focusedCap.id" :cap="focusedCap" />

  <EmptyState
    v-else-if="capId && !focusedCap"
    variant="error"
    title="能力不存在"
    :description="`模块「${module.title}」下未找到能力「${capId}」。`"
  />

  <!-- 按上传、任务、文档和检索组织；深链只展示对应任务。 -->
  <div v-else class="rag" :class="{ dedicated: capId }">
    <ModuleHeader v-if="!capId" :module-id="moduleId" />
    <PageHeading v-else class="rag__page-heading" :icon="capId.includes('upload') ? 'upload' : 'rag'" :title="PAGE_TITLES[capId]" :hint="PAGE_HINTS[capId]" />

    <nav class="rag__nav" aria-label="知识库功能">
      <RouterLink to="/work/libraries">文档集合</RouterLink>
      <RouterLink v-if="canAccess('ingest')" to="/m/rag/rag.upload.file">上传文档</RouterLink>
      <RouterLink to="/m/rag/rag.ingestions.get">入库任务</RouterLink>
      <RouterLink to="/m/rag/rag.documents.list">文档库</RouterLink>
      <RouterLink to="/m/rag/rag.query">知识检索</RouterLink>
      <RouterLink v-if="canAccess('ingest')" to="/work/sources">数据源同步</RouterLink>
      <RouterLink v-if="canAccess('ingest')" to="/work/review">审核与发布</RouterLink>
      <RouterLink v-if="canAccess('ingest')" to="/work/quality">质量评测</RouterLink>
      <RouterLink to="/m/rag">知识库总览</RouterLink>
    </nav>
    <div v-if="!capId || capId === 'rag.upload.file' || capId === 'rag.ingestions.get' || uploadRequested" ref="uploadAnchor" data-rag-section="ingestion">
      <InfoNote v-if="versionWarning" tone="warning" role="alert">{{ versionWarning }}</InfoNote>
      <KnowledgeIngestionPanel :show-upload="canAccess('ingest') && (capId !== 'rag.ingestions.get' || uploadRequested)" @ready="onReady" @open-document="openIngestedDocument" />
    </div>
    <div class="rag__cols">
      <!-- 文档库 -->
      <div v-if="showDocs" class="rag__col" data-rag-section="docs">
        <WorkbenchSection
          v-if="listCap || hitPreview"
          :title="hitPreview ? '命中文档' : capId === 'rag.documents.list' ? '已发布文档' : '文档库'"
          :subtitle="hitPreview ? undefined : '查看已发布的文档版本。上传的新版本完成处理后才出现在这里。'"
        >
          <template #actions>
            <button v-if="hitPreview" type="button" class="btn btn--ghost btn--sm" @click="returnToHit">
              返回检索结果
            </button>
            <button
              v-else
              type="button"
              class="btn btn--primary btn--sm"
              :disabled="docsBusy || !session.hasCredential"
              @click="loadDocs"
            >
              {{ docsBusy ? '刷新中…' : '刷新文档' }}
            </button>
          </template>
          <template #notice>
            <InfoNote v-if="!session.hasCredential" tone="warning">
              请先登录 才能加载文档库。
            </InfoNote>
            <template v-if="!hitPreview && deleteNotice">
              <InfoNote v-if="deleteNotice.stale" tone="warning" role="alert">
                文档 {{ deleteNotice.id }} 已更新，本次未删除。请刷新列表并核对最新版本。
              </InfoNote>
              <InfoNote v-else-if="deleteNotice.error" tone="danger" role="alert">
                文档 {{ deleteNotice.id }} 删除未确认。{{ deleteNotice.error }} 请刷新列表核对后再操作。
              </InfoNote>
              <InfoNote v-else tone="success" role="status">文档 {{ deleteNotice.id }} 已删除。</InfoNote>
            </template>
          </template>

          <template v-if="!hitPreview">
          <form v-if="capId === 'rag.documents.get'" class="rag__lookup" @submit.prevent="viewDetail(typedDocumentId.trim())">
            <label>文档 ID<input v-model="typedDocumentId" class="form-control" required aria-label="查询文档 ID" /></label>
            <button class="btn btn--primary" :disabled="!session.hasCredential || !typedDocumentId.trim()">查看文档详情</button>
          </form>
          <form class="rag__lookup" @submit.prevent="searchDocuments(searchText)">
            <label>搜索文档<input v-model="searchText" class="form-control" type="search" maxlength="128"
              placeholder="名称、文档 ID 或分类" /></label>
            <button class="btn btn--primary" :disabled="docsBusy || !session.hasCredential">搜索</button>
            <button v-if="keyword || searchText" class="btn btn--ghost" type="button" :disabled="docsBusy"
              @click="searchDocuments('')">重置</button>
          </form>
          <PendingSearch :draft="searchText" :applied="keyword" />
          <!-- 可见性分区 tabs：租户库 / 共享库（共享仅 sharedTabEnabled 时出现） -->
          <div class="rag__tabs" role="tablist" aria-label="文档库可见性">
            <button
              type="button"
              role="tab"
              class="rag__tab"
              :class="{ active: visibility === 'tenant' }"
              :aria-selected="visibility === 'tenant'"
              @click="switchTab('tenant')"
            >
              我的租户库
            </button>
            <button
              v-if="sharedTabEnabled"
              type="button"
              role="tab"
              class="rag__tab"
              :class="{ active: visibility === 'public' }"
              :aria-selected="visibility === 'public'"
              @click="switchTab('public')"
            >
              共享知识库
            </button>
          </div>
          <InfoNote v-if="sharedDisabledNote" tone="neutral" class="rag__tabs-note">
            共享知识库当前未开放（服务端 <code>publicEnabled=false</code>），仅显示当前租户文档。
          </InfoNote>

          <div v-if="docsBusy" role="status">正在加载文档…</div>
          <div v-else-if="docsError" class="rag__page-error">
            <InfoNote tone="danger" role="alert">
              {{ visibility === 'public' ? '共享知识库' : '我的租户库' }}第 {{ page }} 页加载失败。{{ docsError }}
            </InfoNote>
            <div class="rag__search-actions">
              <button type="button" class="btn btn--ghost" @click="loadDocs">重试本页</button>
              <button v-if="page > 1" type="button" class="btn btn--ghost" @click="goToPage(page - 1)">上一页</button>
            </div>
          </div>
          <div v-else-if="docs.length" class="rag__table-scroll" tabindex="0" aria-label="文档列表"><table class="rag__doctable"><thead><tr><th>文档名称</th><th>文档 ID</th><th>范围</th><th>类目</th><th>版本</th><th>片段数</th><th>文件大小</th><th>上传时间（北京时间）</th><th>操作</th></tr></thead><tbody>
            <tr v-for="d in docs" :key="d.docId" class="rag__doc">
              <td><strong class="rag__doc-title">{{ d.displayName || '(无标题)' }}</strong></td>
              <td><code class="rag__id">{{ d.docId }}</code></td>
              <td><span class="rag__vis" :data-vis="visibility">{{ visibility === 'public' ? '共享' : '租户' }}</span></td>
              <td>{{ d.category || '未分类' }}</td><td>{{ d.version }}</td><td>{{ d.segmentCount }}</td>
              <td>{{ fmtBytes(d.sizeBytes) }}</td><td>{{ fmtDate(d.uploadedAt) }}</td><td>
              <div class="rag__doc-actions">
                <button
                  v-if="getCap"
                  type="button"
                  class="btn btn--ghost btn--sm"
                  :disabled="loadingDocument(d.docId, visibility) || deletingDocument(d.docId, visibility)"
                  @click="viewDetail(d.docId)"
                >
                  {{ loadingDocument(d.docId, visibility) ? '…' : '详情' }}
                </button>
                <button v-if="visibility === 'tenant' && canAccess('ingest')" class="btn btn--ghost btn--sm" :disabled="deletingDocument(d.docId, visibility)" @click="newVersion(d)">上传新版本</button>
                <template v-if="deleteCap && canDelete">
                  <template v-if="pendingDelete === d || deletingDocument(d.docId, visibility)">
                    <strong class="rag__delete-target">
                      {{ d.displayName || '未命名文档' }} · v{{ d.version }} · {{ d.docId }}
                    </strong>
                    <button
                      type="button"
                      class="btn btn--danger btn--sm"
                      :disabled="deletingDocument(d.docId, visibility)"
                      @click="confirmDelete(d)"
                    >
                      {{ deletingDocument(d.docId, visibility) ? '删除中…' : '确认删除' }}
                    </button>
                    <button type="button" class="btn btn--ghost btn--sm" :disabled="!!deleting" @click="pendingDelete = null">
                      取消
                    </button>
                  </template>
                  <button
                    v-else
                    type="button"
                    class="btn btn--ghost btn--sm rag__del"
                    :disabled="!!deleting || unconfirmed.has(d.docId)"
                    :title="visibility === 'public' ? '删除共享文档需 public-ingest scope' : '删除文档'"
                    @click="pendingDelete = d"
                  >
                    {{ unconfirmed.has(d.docId) ? '待刷新核对' : visibility === 'public' ? '删除 ⚠' : '删除' }}
                  </button>
                </template>
              </div>
              </td>
            </tr>
          </tbody></table></div>

          <EmptyState
            v-else-if="docsLoaded && !docsError"
            variant="empty"
            icon="∅"
            :title="keyword ? '未找到匹配文档' : '没有文档'"
            :description="docsNote || '请刷新文档列表。'"
          />
          <EmptyState
            v-else-if="!docsLoaded"
            variant="empty"
            icon="📚"
            title="尚未加载文档"
            description="点击右上「刷新文档」拉取当前租户文档。"
          />

          <RouterLink v-if="docsLoaded && !docsError && !docsBusy && !total && !keyword && visibility==='tenant' && canAccess('ingest')" class="rag__first" to="/m/rag/rag.upload.file">上传第一份文档 →</RouterLink>
          <!-- 分页控件（仅当前 tab 有文档时出现；页码 / 总数服务端权威） -->
          <nav v-if="docsLoaded && !docsError && !docsBusy && total > 0" class="rag__pager" aria-label="文档分页">
            <button
              type="button"
              class="btn btn--ghost btn--sm"
              :disabled="page <= 1 || docsBusy"
              @click="goToPage(page - 1)"
            >
              上一页
            </button>
            <span class="rag__pager-info" aria-live="polite">
              第 {{ page }} / {{ totalPages }} 页 · 共 {{ total }} 条
            </span>
            <button
              type="button"
              class="btn btn--ghost btn--sm"
              :disabled="page >= totalPages || docsBusy"
              @click="goToPage(page + 1)"
            >
              下一页
            </button>
            <label class="rag__pager-size">
              每页
              <select
                class="form-control"
                :value="pageSize"
                :disabled="docsBusy"
                aria-label="每页条数"
                @change="changePageSize(Number(($event.target as HTMLSelectElement).value))"
              >
                <option v-for="n in PAGE_SIZE_OPTIONS" :key="n" :value="n">{{ n }}</option>
              </select>
              条
            </label>
          </nav>

          </template>
          <!-- 文档详情 -->
          <div v-if="detailDocId" ref="detailAnchor" tabindex="-1" class="rag__detail" aria-live="polite">
            <h3 class="rag__detail-title">
              文档详情 · {{ detailVisibility === 'public' ? '共享知识库' : '我的租户库' }} · <code>{{ detailDocId }}</code>
            </h3>
            <p v-if="detailBusy" class="rag__muted">加载中…</p>
            <template v-else-if="detailError">
              <InfoNote tone="danger" role="alert">{{ detailError }}</InfoNote>
              <button
                type="button"
                class="btn btn--ghost"
                :disabled="!session.hasCredential || deletingDocument(detailDocId, detailVisibility)"
                @click="viewDetail(detailDocId, detailVisibility)"
              >重试详情</button>
            </template>
            <div v-else-if="detailData != null">
              <KnowledgeDocumentDetails :document="detailData" />
              <button v-if="detailVisibility === 'tenant' && canAccess('ingest')" class="btn btn--ghost" :disabled="deletingDocument(detailData.docId, detailVisibility)" @click="newVersion(detailData)">上传新版本</button>
            </div>
            <p v-else class="rag__muted">无详情返回。</p>
          </div>
        </WorkbenchSection>
      </div>

      <!-- 检索台 -->
      <div v-if="showQuery" class="rag__col" data-rag-section="query">
        <WorkbenchSection
          v-if="queryCap"
          title="检索台"
          subtitle="检索当前账号可访问的已发布内容，按相关度排序。要限定文档范围，请到文档集合运行检索对比。"
        >
          <template #notice>
            <!-- 语义就绪：如实展示当前后端实际形态（技术 provider / 模型 + 混排开关）。 -->
            <InfoNote v-if="ragRuntime?.semantic" tone="success">
              <details><summary>语义就绪 · 查看检索配置</summary>向量模型 <code>{{ ragRuntime.embeddingModel }}</code>（<code>{{
                ragRuntime.embeddingProvider
              }}</code>）· 向量库 <code>{{ ragRuntime.vectorStoreProvider }}</code>。
              <br />
              混排：ES 全文 <strong>{{ onOff(ragRuntime.esHybridEnabled) }}</strong> · 关键词
              <strong>{{ onOff(ragRuntime.keywordHybridEnabled) }}</strong> · GraphRAG
              <strong>{{ onOff(ragRuntime.graphEnabled) }}</strong> · 多模态
              <strong>{{ onOff(ragRuntime.multimodalEnabled) }}</strong> · 融合
              <code>{{ ragRuntime.fusionStrategy }}</code>。</details>
            </InfoNote>
            <!-- 降级 或 未探测到运行时：诚实回退到 HashEmbedding 提示（安全默认）。 -->
            <InfoNote v-else tone="warning">
              <strong>{{ ragRuntime ? '语义检索未就绪' : '暂时无法确认语义检索状态' }}</strong>。建议使用原文中的关键词，并核对来源。
              <details><summary>查看配置说明</summary>默认降级模式 HashEmbedding 提供非真实语义匹配。管理员可核对向量库（如 qdrant）和向量模型配置。</details>
            </InfoNote>
            <InfoNote v-if="!queryGate.allowed && queryGate.reason" tone="warning">
              {{ queryGate.reason }}
            </InfoNote>
          </template>

          <div class="rag__search">
            <label class="rag__field rag__field--wide">
              你想查找什么？
              <textarea
                v-model="query"
                class="form-control"
                rows="2"
                placeholder="退款政策是什么？"
                ref="queryInput"
                aria-label="检索查询"
              />
            </label>
            <div class="rag__params">
              <label class="rag__field">
                最多返回条数（TopK）
                <input v-model.number="topK" class="form-control" type="number" min="1" max="50" />
              </label>
              <label class="rag__field">
                最低相关分（0 到 1）
                <input
                  v-model.number="minScore"
                  class="form-control"
                  type="number"
                  min="0"
                  max="1"
                  step="0.01"
                  placeholder="可选"
                />
              </label>
              <label class="rag__field">
                类目
                <input v-model="category" class="form-control" type="text" placeholder="可选" />
              </label>
            </div>
            <p v-if="topKError" class="rag__field-err" role="alert">{{ topKError }}</p>
            <p v-if="minScoreError" class="rag__field-err" role="alert">{{ minScoreError }}</p>

            <label>
              <input type="checkbox" v-model="collectMiss" :disabled="searchBusy" />
              开启后，检索无命中时自动将问题发给租户知识运营人员，请勿填写敏感信息。
            </label>
            <div class="rag__search-actions">
              <button
                v-if="searchBusy"
                type="button"
                class="btn btn--danger"
                @click="cancelSearch"
              >
                取消检索
              </button>
              <button v-else type="button" class="btn btn--primary" :disabled="!canSearch" @click="runSearch">
                检索
              </button>
            </div>

            <InfoNote v-if="searchError" tone="danger" role="alert">{{ searchError }}</InfoNote>

            <div v-if="searched && !searchError && !searchBusy" class="rag__snapshot" role="status">
              <strong>检索结果 · {{ submittedQuery }}</strong>
              <span>{{ submittedOptions }}</span>
              <span v-if="submittedQuery !== query.trim() || optionSummary !== submittedOptions">输入已更改，请重新检索以更新结果。</span>
            </div>
            <!-- 结果卡（分数排序） -->
            <PagedList v-if="hits && hits.length" :rows="hits ?? []" label="检索命中" v-slot="{items:subset}"><ul class="rag__hits" aria-live="polite">
              <li v-for="(h, i) in subset" :key="i" class="rag__hit">
                <div class="rag__hit-head">
                  <span class="rag__score" :title="`相关度分数 ${h.score ?? '未知'}`">
                    {{ fmtScore(h.score) }}
                  </span>
                  <code v-if="h.docId" class="rag__id">{{ h.docId }}</code>
                  <span v-if="h.category" class="rag__cat">{{ h.category }}</span>
                  <!-- 命中来源 visibility 徽章：只读服务端 hit.visibility，绝不推断 -->
                  <span v-if="h.visibility" class="rag__vis" :data-vis="h.visibility">
                    {{ h.visibility === 'public' ? '共享' : '租户' }}
                  </span>
                </div>
                <dl class="rag__hit-facts"><dt>文档名称</dt><dd>{{ h.displayName || '未提供' }}</dd><dt>文档 ID</dt><dd>{{ h.docId || '未提供' }}</dd><dt>文档版本</dt><dd>{{ h.version || '未提供' }}</dd><dt>片段编号</dt><dd>{{ h.index ?? '未提供' }}</dd><dt>检索来源</dt><dd>{{ h.source || '未提供' }}</dd></dl>
                <p v-if="h.text" class="rag__hit-text"><span
                    v-for="(s, si) in segmentsFor(h.text)"
                    :key="si"
                    :class="{ 'rag__mark': s.hit }"
                  >{{ s.text }}</span></p>
                <p v-else class="rag__muted">（该命中项无文本字段）</p>
                <KnowledgeSourceDetails :metadata="h.sourceMetadata" />
                <button
                  v-if="h.docId && getCap"
                  type="button"
                  class="btn btn--ghost btn--sm rag__hit-open"
                  @click="openHit(h, $event)"
                >
                  查看文档
                </button>
              </li>
            </ul></PagedList>
            <EmptyState
              v-else-if="hits && !hits.length"
              variant="empty"
              icon="∅"
              title="无命中"
              description="没有匹配的文档。放宽最低分或先入库更多文档。"
            />
            <!-- 兜底：无法解析为结果集时用 ResponseViewer -->
            <div v-else-if="searchFallback" class="rag__fallback">
              <ResponseViewer phase="success" :data="searchResult" />
            </div>
            <EmptyState
              v-else-if="!searched && !searchBusy"
              variant="empty"
              icon="🔎"
              title="尚未检索"
              description="输入查询并点击「检索」。"
            />
            <p v-if="missNote" role="status">{{ missNote }}</p>
            <div v-for="entry in visibleReceipts" :key="entry.key" class="rag__receipt">
              <strong>{{ currentFeedback === entry.question ? '本次问题反馈' : '此前问题反馈' }} · {{ entry.question }}</strong>
              <span v-if="entry.state === 'sending'" role="status">正在提交未命中反馈…</span>
              <span v-else-if="entry.state === 'sent'" role="status">已发送到知识运营收件箱。</span>
              <template v-else>
                <span role="alert">反馈回执未确认。{{ entry.error }}</span>
                <span>重试沿用原提交编号，不会重新检索。</span>
                <button
                  type="button"
                  class="btn btn--ghost"
                  :aria-label="'仅重试反馈 · ' + entry.question"
                  @click="sendMiss(entry, true)"
                >仅重试反馈</button>
              </template>
            </div>
          </div>
        </WorkbenchSection>
      </div>
    </div>

    <KnowledgeSyncPanel v-if="!capId && canAccess('ingest')" />
    <KnowledgeOperationsPanel v-if="!capId" :query="query" />
    <RetrievalQualityPanel v-if="canAccess('ingest') && (!capId || capId === 'rag.query')" />

    <!-- 文档入库（租户库 file/json/obsidian 需 ingest；共享库另有专用入口需 public-ingest） -->
    <WorkbenchSection
      v-if="!capId && (tenantUploadRunners.length || sharedUploadRunners.length)"
      title="其他接入方式"
      subtitle="共享文件、JSON 和 Obsidian 使用原有同步入口；不提供异步任务恢复。"
      collapsible
      :default-open="false"
      data-rag-section="upload"
    >
      <template #notice>
        <InfoNote tone="warning">
          租户库入库需 <strong>{{ ingestScopeHint }}</strong> scope；若当前凭证不具备，将返回 403（已翻译为人话提示）。成功入库后文档库自动刷新。
        </InfoNote>
        <InfoNote v-if="sharedTabEnabled" tone="neutral">
          「<strong>共享库</strong>」入库写公共分区，将对<strong>所有租户</strong>检索可见，需 <code>public-ingest</code> scope（与租户库入口分开）。<span v-if="!sharedImagesSupported">共享图片入库暂不支持，仅文本 / JSON。</span>
        </InfoNote>
      </template>
      <div class="rag__runners">
        <p class="rag__uplabel">当前租户库</p>
        <CapabilityRunner
          v-for="c in tenantUploadRunners"
          :key="c.id"
          :cap="c"
          @result="onUploaded"
        />
        <template v-if="sharedUploadRunners.length">
          <p class="rag__uplabel rag__uplabel--shared">共享知识库（全租户可检索 · 需 public-ingest）</p>
          <CapabilityRunner
            v-for="c in sharedUploadRunners"
            :key="c.id"
            :cap="c"
            @result="onUploaded"
          />
        </template>
      </div>
    </WorkbenchSection>

    <!-- GraphRAG：文案按目录 state 动态呈现（ready 可执行；flag-off 诚实锁定） -->
    <WorkbenchSection
      v-if="!capId && graphRunners.length"
      title="GraphRAG（图谱增强）"
      :subtitle="graphOff ? '基于实体关系图的检索增强。需开启 feature flag 后方可执行。' : '基于实体关系图的检索增强。'"
      collapsible
      :default-open="false"
      data-rag-section="graph"
    >
      <template #notice>
        <InfoNote v-if="graphOff" tone="neutral">
          <strong>未启用：</strong>需开启 <code>{{ graphFlag }}=true</code>。未启用时仅可预览 / 复制 curl，执行将被闸门拦截。
        </InfoNote>
      </template>
      <div class="rag__runners">
        <CapabilityRunner v-for="c in graphRunners" :key="c.id" :cap="c" />
      </div>
    </WorkbenchSection>
  </div>
</template>

<style scoped>
.rag {
  max-width: var(--content-max);
  margin: 0 auto;
  padding: var(--space-6) var(--space-5);
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}
.rag__cols {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-5);
  align-items: start;
}
.rag__col {
  min-width: 0;
}
.rag__muted {
  font-size: var(--fs-sm);
  color: var(--text-subtle);
}

/* 可见性 tabs（分段控件） */
.rag__tabs {
  display: inline-flex;
  gap: 2px;
  padding: 3px;
  margin-bottom: var(--space-3);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
}
.rag__tab {
  padding: 5px 12px;
  font-size: var(--fs-sm);
  color: var(--text-muted);
  background: transparent;
  border: none;
  border-radius: var(--radius-sm);
  cursor: pointer;
  transition: background var(--dur) var(--ease), color var(--dur) var(--ease);
}
.rag__tab:hover {
  color: var(--text);
}
.rag__tab.active {
  color: var(--primary);
  background: var(--surface);
  box-shadow: inset 0 0 0 1px var(--primary-border);
}
.rag__tabs-note {
  margin-bottom: var(--space-3);
}
/* visibility 徽章：租户=primary、共享=stream（图标+文字双标，AA） */
.rag__vis {
  font-size: var(--fs-xs);
  padding: 0 6px;
  border-radius: var(--radius-sm);
}
.rag__vis[data-vis='tenant'] {
  color: var(--primary);
  background: var(--primary-soft);
  border: 1px solid var(--primary-border);
}
.rag__vis[data-vis='public'] {
  color: var(--stream);
  background: var(--stream-soft);
  border: 1px solid var(--stream-border);
}

/* 分页控件 */
.rag__pager {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: var(--space-3);
  margin-top: var(--space-3);
  flex-wrap: wrap;
}
.rag__pager-info {
  font-size: var(--fs-xs);
  color: var(--text-subtle);
  white-space: nowrap;
}
.rag__pager-size {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--fs-xs);
  color: var(--text-subtle);
  white-space: nowrap;
}
.rag__pager-size .form-control {
  width: auto;
  padding: 2px 6px;
  font-size: var(--fs-xs);
}

/* 入库可见性选择 */
.rag__upvis {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  margin-top: var(--space-2);
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
.rag__upvis-label {
  color: var(--text-subtle);
}
.rag__radio {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  cursor: pointer;
}
.rag__hit-open {
  margin-top: var(--space-2);
}
.rag__jobs {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}
.rag__joblist {
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin: 0;
  padding: 0;
}
.rag__job {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  font-size: var(--fs-sm);
}
.rag__job-st {
  font-size: var(--fs-xs);
  padding: 0 6px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border);
}
.rag__job-st[data-st='READY'] {
  color: var(--success, var(--primary));
}
.rag__job-st[data-st='FAILED'] {
  color: var(--danger);
}
.rag__confirm {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
}
.rag__shared-imgoff {
  display: inline-block;
  margin-left: 4px;
}
.rag__doc-title {
  display: block;
  font-size: var(--fs-sm);
  color: var(--text);
  overflow-wrap: anywhere;
}
.rag__doc-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
.rag__page-error {
  display: grid;
  gap: var(--space-3);
  overflow-wrap: anywhere;
}
.rag__delete-target {
  flex-basis: 100%;
  color: var(--danger);
  overflow-wrap: anywhere;
}
.rag__del:hover {
  color: var(--danger);
}
.rag__cat {
  font-size: var(--fs-xs);
  color: var(--primary);
  background: var(--primary-soft);
  border: 1px solid var(--primary-border);
  border-radius: var(--radius-sm);
  padding: 0 6px;
}
.rag__id {
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
  background: var(--surface-2);
  padding: 1px 6px;
  border-radius: var(--radius-sm);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 18ch;
}
.rag__detail {
  margin-top: var(--space-4);
  padding-top: var(--space-3);
  border-top: 1px solid var(--border);
}
.rag__detail > .btn {
  margin-top: var(--space-2);
}
.rag__detail-title {
  overflow-wrap: anywhere;
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  color: var(--text-muted);
  margin-bottom: var(--space-2);
}
.rag__detail-title code {
  font-family: var(--font-mono);
  color: var(--primary);
}
.rag__json {
  padding: var(--space-3);
  background: var(--code-bg);
  border: 1px solid var(--code-border);
  border-radius: var(--radius);
  overflow: auto;
  max-height: 320px;
}

/* 检索台 */
.rag__search {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}
.rag__field-err {
  margin: 0;
  font-size: var(--fs-sm);
  color: var(--danger);
}
.rag__field {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
.rag__params {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-3);
}
/* 手机档：TopK/最低分/类目三列塌单列，避免挤成三窄条 */
@media (max-width: 640px) {
  .rag__params {
    grid-template-columns: minmax(0, 1fr);
  }
}
.rag__receipt {
  display: grid;
  justify-items: start;
  gap: var(--space-2);
  padding: var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  overflow-wrap: anywhere;
}
.rag__receipt [role="alert"] {
  color: var(--danger);
}
.rag__search-actions {
  display: flex;
  gap: var(--space-2);
}
.rag__hits {
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}
.rag__hit {
  padding: var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--surface);
}
.rag__hit-head {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
  flex-wrap: wrap;
}
.rag__score {
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  font-weight: var(--fw-bold);
  color: var(--success);
  background: var(--success-soft);
  border: 1px solid var(--success-border);
  border-radius: var(--radius-sm);
  padding: 1px 8px;
}
.rag__hit-text {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: var(--fs-sm);
  color: var(--text);
  line-height: 1.55;
  word-break: break-word;
}
.rag__mark {
  border-radius: 3px;
  padding: 0 1px;
  color: var(--text);
  background: var(--warning-soft);
  box-shadow: 0 0 0 1px var(--warning-border);
}
.rag__fallback {
  min-height: 200px;
  border: 1px solid var(--code-border);
  border-radius: var(--radius);
  background: var(--code-bg);
  overflow: hidden;
}

/* 运行器分区（入库 / GraphRAG）：纵向堆叠 */
.rag__runners {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}
.rag__uplabel {
  margin: 0;
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  color: var(--text-muted);
}
.rag__uplabel--shared {
  color: var(--stream, var(--primary));
}

@media (max-width: 1023px) {
  .rag__cols {
    grid-template-columns: minmax(0, 1fr);
  }
}
/* 任务卡片纵排；字段分列，窄屏仅表格自身横向滚动。 */
.rag__page-heading h1 { font-size:var(--fs-xl); margin:0 0 var(--space-2); }
.rag__page-heading p { color:var(--text-muted); font-size:var(--fs-sm); line-height:1.6; }
.rag__nav,.rag__lookup { display:flex; flex-wrap:wrap; gap:var(--space-3); align-items:center; }
.rag__nav a { font-size:var(--fs-sm); padding:var(--space-2) var(--space-3); border:1px solid var(--border); border-radius:var(--radius); }
.rag__lookup { margin-bottom:var(--space-4); align-items:flex-end; }.rag__lookup label { display:grid; gap:var(--space-2); }
.rag__table-scroll { overflow:auto; width:100%; margin-top:var(--space-4); }
.rag__doctable { width:100%; border-collapse:collapse; font-size:var(--fs-sm); }
.rag__doctable .rag__doc { display:table-row; border:0; padding:0; }
.rag__doctable .rag__id { max-width:none; white-space:normal; overflow:visible; }
.rag__doctable th,.rag__doctable td { padding:var(--space-3); border-bottom:1px solid var(--border); text-align:left; vertical-align:top; min-width:90px; max-width:240px; overflow-wrap:anywhere; }
.rag__doctable th { white-space:nowrap; color:var(--text-muted); background:var(--surface-2); }
.rag__doctable th:last-child,.rag__doctable td:last-child { position:sticky; right:0; background:var(--surface); min-width:150px; }
.rag__hit-facts { display:grid; grid-template-columns:auto 1fr; gap:var(--space-2) var(--space-3); font-size:var(--fs-sm); }
.rag__hit-facts dt { color:var(--text-muted); }.rag__hit-facts dd { margin:0; overflow-wrap:anywhere; }

.dedicated :deep(.wb-sec) {background:var(--surface);border:1px solid var(--border);border-radius:16px;padding:clamp(14px,2vw,24px);min-width:0;margin:0}
.dedicated :deep(.wb-sec::before){display:none}
.dedicated [data-rag-section="ingestion"]{display:grid;gap:16px;grid-template-columns:minmax(0,1fr)}
.rag__nav{gap:4px;padding:5px;background:var(--surface);border:1px solid var(--border);border-radius:12px}
.rag__nav a{border:0;text-decoration:none;color:var(--text-muted);font-weight:550}
.rag__nav a:hover,.rag__nav .router-link-exact-active{background:var(--primary-soft);color:var(--primary)}
.rag__first{display:block;text-align:center;color:var(--primary);font-size:var(--fs-sm)}
.rag__snapshot{display:grid;gap:4px;background:var(--primary-soft);padding:14px;border-radius:10px;overflow-wrap:anywhere;font-size:var(--fs-sm)}
.rag__lookup label{flex:1;min-width:min(200px,100%);max-width:500px}
@media(max-width:600px){
 .rag__nav{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));text-align:center}
 .rag__nav a{padding:9px 2px;font-size:13px}
 .dedicated :deep(.wb-sec__head){flex-wrap:wrap}
}
</style>
