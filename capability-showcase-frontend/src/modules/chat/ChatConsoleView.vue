<script setup lang="ts">
import { useActiveRail } from '../../composables/useActiveRail'
import { executionShortcut } from '../../utils/executionShortcut'
import { computed, inject, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { RouterLink, routerKey } from 'vue-router'
import { moveSelection } from '../../utils/selectionKeys'
import { chatModes, isChatMode } from './modes'
import { useCatalogStore } from '../../stores/catalog'
import { useSessionStore } from '../../stores/session'
import { executionGate } from '../../utils/gate'
import { renderMarkdown } from '../../utils/markdown'
import { downloadText } from '../../utils/download'
import { tryParseJson } from '../../utils/json'
import { useCapabilityRun, type RunPhase } from '../../composables/useCapabilityRun'
import type { Capability } from '../../types/catalog'
import type { FormValues } from '../../utils/validation'
import CapabilityRunner from '../../components/capability/CapabilityRunner.vue'
import EmptyState from '../../components/common/EmptyState.vue'
import CopyButton from '../../components/common/CopyButton.vue'
import ChatToolsPanel from './ChatToolsPanel.vue'

const props = defineProps<{ moduleId: string; capId?: string }>()
const catalog = useCatalogStore()
const session = useSessionStore()

// ── 统一模式：chat 模块的对话类能力（经 capabilityById 取，缺失自动跳过）──
const router = inject(routerKey, null)
const memoryHref = router?.resolve('/memories').href ?? import.meta.env.BASE_URL + 'memories'

const availableModes = computed(() =>
  chatModes.map((m) => ({ ...m, cap: catalog.capabilityById(m.id) })).filter(
    (m): m is (typeof chatModes)[number] & { cap: Capability } => !!m.cap,
  ),
)
function modeLabelFor(id: string): string {
  return chatModes.find((m) => m.id === id)?.label ?? id
}

const selectedCap = computed(() => (props.capId ? catalog.capabilityById(props.capId) : undefined))
/** 非对话模式（抽取/画像/缓存等）走通用运行器，侧栏才能整页跳到指定能力。 */
const delegateToRunner = computed(() => !!selectedCap.value && !isChatMode(selectedCap.value.id))

function pickInitialMode(): string {
  if (props.capId && isChatMode(props.capId)) return props.capId
  if (catalog.capabilityById('chat.stream')) return 'chat.stream'
  if (catalog.capabilityById('chat.sync')) return 'chat.sync'
  return availableModes.value[0]?.id ?? 'chat.stream'
}
const modeId = ref<string>(pickInitialMode())
const rail = ref<HTMLElement>()
// 同一对话的模式切换只产生导航记录，不重建会话或把输入写入地址。
function chooseMode(id: string) {
  if (working.value || !isChatMode(id)) return
  if (!router) {
    modeId.value = id
    return
  }
  const { query, hash } = router.currentRoute.value
  void router.push({ path: '/m/chat/' + id, query, hash })
}
watch(() => props.capId, () => { modeId.value = pickInitialMode() })
useActiveRail(rail, '[aria-selected=true]', [modeId, availableModes])

const activeCap = computed(() => catalog.capabilityById(modeId.value))
// activeCap 恒为对话模式能力；无对话能力时下方 EmptyState 兜底，run.* 不会被访问。
const run = useCapabilityRun(() => activeCap.value as Capability)

const activeGate = computed(() =>
  activeCap.value
    ? executionGate(activeCap.value, { ...session.permissionContext() })
    : { allowed: false, reason: '当前无可用对话能力。' },
)

// ── 对话流 ──
import { useDesk } from '../work/desk'
import Drawer from '../work/Drawer.vue'
import ModelDuel from '../work/ModelDuel.vue'
import PagedList from '../_shared/PagedList.vue'
import { submitFeedback } from '../../api/knowledgeOperations'
import { requestUuid } from '../../utils/requestUuid'
import { useConfirmation } from '../work/confirmation'
import { useAbortable } from '../../composables/useAbortable'
import { humanizeError } from '../../api/errors'
const ask = useConfirmation()
// 评价按消息独立完成，共享的信号只在页面卸载时取消，不互相中止。
const feedback = new AbortController()
onUnmounted(() => feedback.abort())
import { governanceJson } from '../../api/governanceTransport'
import AssetPicker from '../work/AssetPicker.vue'
import { root } from '../work/assets'
interface Source {
  document: string
  title: string
  version?: string
  segment: string
  excerpt: string
}
interface AgentAnswer {
  reply: string
  elapsed: number
  trace: string
  sources?: Source[]
}
const agentPanel = ref(false),
  agentId = ref(''),
  agentBusy = ref(false),
  agentRequest = useAbortable()
const working = computed(() => run.running.value || agentBusy.value)
interface ChatMsg {
  sources?: Source[]
  agentId?: string
  vote?: string
  pending?: 'confirming' | 'sending'
  failure?: string
  feedbackKey?: string
  id: number
  role: 'user' | 'assistant' | 'system'
  text: string
  html?: string
  streaming?: boolean
  error?: boolean
  aborted?: boolean
  mode?: string
  elapsedMs?: number
  traceId?: string | null
  memoryNotice?: string
  memoryReferences?: number[]
  src?: FormValues
}
const messages = ref<ChatMsg[]>([])
const activeAsstId = ref<number | null>(null)
let seq = 0

const message = ref('')
const extractDraft = ref('')
// 每个浏览器会话生成唯一 chatId：避免多标签/多次会话共享服务端对话记忆（写死 'default' 会串上下文）。
// 用户仍可在「参数」里手动改写以复用某会话；「清空对话」会换成新的 chatId 开启全新会话。
function newChatId(): string {
  const rand =
    typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
      ? crypto.randomUUID().slice(0, 8)
      : Math.random().toString(36).slice(2, 10)
  return `web-${rand}`
}
const chatId = ref(newChatId())
const category = ref('')
const showParams = ref(false)

const tools = ref<InstanceType<typeof ChatToolsPanel>>()
const transcriptEl = ref<HTMLElement | null>(null)
const readingEarlier = ref(false)
const moreMenu = ref<HTMLDetailsElement>()
function syncMenu(event: Event) {
  const menu = moreMenu.value
  if (!menu?.open) return
  const panel = menu.querySelector('div')
  const code = menu.querySelector('code')
  if (!panel || !code) return
  // 超长会话号独立滚动，普通编号不增加 Tab 停靠点。
  if (code.scrollHeight > code.clientHeight + 1) code.tabIndex = 0
  else code.removeAttribute('tabindex')
  if (event.type === 'toggle') {
    code.scrollTop = 0
    panel.scrollTop = 0
  }
  panel.scrollIntoView?.({ block: 'nearest', inline: 'nearest' })
}
function closeMore(restore = false) {
  const menu = moreMenu.value
  if (!menu?.open) return
  menu.open = false
  if (restore) menu.querySelector('summary')?.focus()
}
function outsideMore(event: Event) {
  if (!moreMenu.value?.contains(event.target as Node)) closeMore()
}
onMounted(() => {
  document.addEventListener('focusin', outsideMore)
  document.addEventListener('click', outsideMore)
  window.addEventListener('resize', syncMenu)
})
onUnmounted(() => {
  document.removeEventListener('focusin', outsideMore)
  document.removeEventListener('click', outsideMore)
  window.removeEventListener('resize', syncMenu)
})

/** 自动滚动守卫：用户上滑离底超过此阈值即暂停跟随（防流式/软键盘弹出时强拽回底部）。 */
const AUTO_SCROLL_SLACK = 80
function isNearBottom(el: HTMLElement): boolean {
  return el.scrollHeight - el.scrollTop - el.clientHeight <= AUTO_SCROLL_SLACK
}
function updateReadingPosition() {
  readingEarlier.value = !!transcriptEl.value && !isNearBottom(transcriptEl.value)
}
// 长回答换行会改变内容高度，浏览器未必派发滚动事件。仅续接正在跟随的会话。
watch(transcriptEl, (log, _, cleanup) => {
  if (!log) return
  const follow = () => {
    if (messages.value.length && !readingEarlier.value) log.scrollTop = log.scrollHeight
  }
  // WebKit 可能先因缩放派发 scroll，再通知 ResizeObserver。先续接，防止误判为手动回看。
  window.addEventListener('resize', follow)
  const observer = typeof ResizeObserver === 'undefined' ? undefined : new ResizeObserver(follow)
  observer?.observe(log)
  cleanup(() => {
    window.removeEventListener('resize', follow)
    observer?.disconnect()
  })
}, { flush: 'post' })

function jumpToLatest() {
  transcriptEl.value?.focus({ preventScroll: true })
  scrollToBottom(true)
}
function scrollToBottom(force = false): void {
  // 判定须在 nextTick 前取当前滚动位（新内容渲染后 scrollHeight 已变大、判定必假）
  const el = transcriptEl.value
  if (el && !force && !isNearBottom(el)) {
    readingEarlier.value = true
    return
  }
  readingEarlier.value = false
  void nextTick(() => {
    const target = transcriptEl.value
    if (target) target.scrollTop = target.scrollHeight
  })
}
function patch(id: number, fn: (m: ChatMsg) => void): void {
  const m = messages.value.find((x) => x.id === id)
  if (m) fn(m)
}
function pushSystem(text: string): void {
  messages.value.push({ id: ++seq, role: 'system', text })
  scrollToBottom()
}

// 逐 token 更新当前助手气泡（流式）。
watch(
  () => run.sse.tokens,
  (t) => {
    const id = activeAsstId.value
    if (id != null && run.isSse.value) {
      patch(id, (m) => {
        m.text = t
      })
      scrollToBottom()
    }
  },
)
// 护栏 / 接地校验旁路提示 → 系统消息条。
watch(
  () => run.sse.note,
  (note) => {
    if (note) pushSystem(note)
  },
)
// 终态：定稿助手气泡（成功渲染 markdown / 错误 / 中断）。
watch(
  () => run.phase.value,
  (phase) => finalizeIfTerminal(phase),
)

function finalizeIfTerminal(phase: RunPhase): void {
  const id = activeAsstId.value
  if (id == null) return
  const sse = run.isSse.value
  const terminal = sse
    ? phase === 'done' || phase === 'aborted' || phase === 'error'
    : phase === 'success' || phase === 'error' || phase === 'aborted'
  if (!terminal) return

  patch(id, (m) => {
    m.streaming = false
    m.elapsedMs = run.elapsedMs.value || undefined
    m.traceId = run.traceId.value
    if (phase === 'error') {
      if (sse && run.sse.tokens) {
        // 流中途出错但已收到部分内容：保留正文（渲染 markdown），错误另起系统条提示，不抹掉已收 token。
        m.text = run.sse.tokens
        m.html = renderMarkdown(m.text)
        pushSystem(`流错误：${run.errorMessage.value ?? '未知错误'}`)
      } else {
        m.error = true
        m.text = run.errorMessage.value ?? m.text ?? '请求失败。'
      }
    } else if (phase === 'aborted') {
      m.aborted = true
      if (sse) m.text = run.sse.tokens
      m.text = `${m.text ? `${m.text}\n\n` : ''}（已中断）`
    } else {
      // success / done
      if (sse) {
        m.text = run.sse.tokens
      } else {
        const data = run.result.value?.data as Record<string, unknown> | undefined
        const reply =
          (data && typeof data.reply === 'string' && data.reply) ||
          run.result.value?.text ||
          (data ? JSON.stringify(data, null, 2) : '')
        m.text = String(reply)
        if (Array.isArray(data?.memoryReferences))
          m.memoryReferences = data.memoryReferences.filter(Number.isSafeInteger)
        if (data?.preferenceStatus === 'pending') m.memoryNotice = '新记忆待确认，确认后才能跨会话使用。'
        if (data?.preferenceStatus === 'declined')
          m.memoryNotice = '本轮未新增记忆，可查看已有记录和记忆设置。'
        if (data?.preferenceStatus === 'unknown') m.memoryNotice = '保存结果暂时未知，请先核对记忆列表。'
      }
      m.html = renderMarkdown(m.text)
    }
  })
  activeAsstId.value = null
  scrollToBottom()
}

function buildValues(cap: Capability, text: string): FormValues {
  const names = new Set(cap.params.map((p) => p.name))
  const v: FormValues = {}
  if (names.has('message')) v.message = text
  if (names.has('chatId')) v.chatId = chatId.value.trim() || 'default'
  if (names.has('category') && category.value.trim()) v.category = category.value.trim()
  return v
}

function startAssistant(cap: Capability, values: FormValues): void {
  const asstId = ++seq
  messages.value.push({
    id: asstId,
    role: 'assistant',
    text: '',
    streaming: run.isSse.value,
    mode: modeLabelFor(cap.id),
    src: { ...values },
  })
  activeAsstId.value = asstId
  // 用户刚发送：无条件滚到底（不受上滑守卫影响）
  scrollToBottom(true)
}

const canSend = computed(() => activeGate.value.allowed && !working.value && message.value.trim().length > 0)

async function consult(id: string, text: string, repeat = false) {
  if (!id || working.value || !text || text.length > 4000) return
  if (
    !(await ask(`将本条问题发送给已发布的智能体「${id}」，不携带会话历史。可能产生费用并调用已配置工具，确认继续？`, '发送给智能体'))
  )
    return
  const { signal } = agentRequest.fresh()
  agentBusy.value = true
  agentPanel.value = false
  if (!repeat) {
    messages.value.push({ id: ++seq, role: 'user', text })
    message.value = ''
  }
  const current = ++seq
  messages.value.push({
    id: current,
    role: 'assistant',
    agentId: id,
    mode: '智能体',
    text: '',
    streaming: true,
    src: { message: text },
  })
  scrollToBottom(true)
  try {
    const answer = await governanceJson<AgentAnswer>(
      root + '/run/' + encodeURIComponent(id),
      session.runContext(signal),
      'POST',
      { question: text },
    )
    if (!signal.aborted)
      patch(current, (m) => {
        m.text = answer.reply
        m.html = renderMarkdown(answer.reply)
        m.sources = answer.sources
        m.elapsedMs = answer.elapsed
        m.traceId = answer.trace
      })
  } catch (e) {
    patch(current, (m) => {
      m.aborted = signal.aborted
      m.error = !signal.aborted
      m.text = signal.aborted ? '已停止等待，请核对实际执行状态' : humanizeError(e)
    })
  } finally {
    agentBusy.value = false
    patch(current, (m) => {
      m.streaming = false
    })
    scrollToBottom()
  }
}
async function send(): Promise<void> {
  const cap = activeCap.value
  const text = message.value.trim()
  if (!cap || !text || working.value || !activeGate.value.allowed) return
  const values = buildValues(cap, text)
  messages.value.push({ id: ++seq, role: 'user', text })
  message.value = ''
  startAssistant(cap, values)
  await run.run(values)
}

async function regenerate(src: ChatMsg): Promise<void> {
  if (src.agentId) return consult(src.agentId, String(src.src?.message || ''), true)
  const cap = activeCap.value
  if (!cap || working.value || !src.src || !activeGate.value.allowed) return
  startAssistant(cap, src.src)
  await run.run(src.src)
}

function stop(): void {
  agentRequest.abort()
  run.abort()
}
const sessionEpoch = ref(0)
type Thread = {
  key: symbol
  title: string
  group: string
  pinned: boolean
  id: string
  mode: string
  draft: string
  extractDraft: string
  agent: string
  category: string
  items: ChatMsg[]
}
const archive = useDesk('chats', () => ref<Thread[]>([]))
const opened = ref(false),
  term = ref(''),
  filter = ref(''),
  duel = ref(false)
let threadKey = Symbol()
const threads = computed(() =>
  archive.value
    .filter(
      (t) =>
        (!filter.value || filter.value === t.group) &&
        [t.title, t.group, ...t.items.map((m) => m.text)].some((s) =>
          s.toLowerCase().includes(term.value.trim().toLowerCase()),
        ),
    )
    .sort((a, b) => Number(b.pinned) - Number(a.pinned)),
)
function showThreads() {
  stash()
  term.value = ''
  filter.value = ''
  opened.value = true
}
function stash() {
  const prev = archive.value.find((t) => t.key === threadKey)
  if (!messages.value.length && !message.value.trim() && !extractDraft.value.trim() && !prev) return
  const t = {
    key: threadKey,
    title: prev?.title || messages.value.find((m) => m.role === 'user')?.text.slice(0, 36) || '未发送草稿',
    group: prev?.group || '',
    pinned: prev?.pinned || false,
    id: chatId.value,
    mode: modeId.value,
    draft: message.value,
    extractDraft: extractDraft.value,
    agent: agentId.value,
    category: category.value,
    // 在途评价保留原消息引用，回执到达时同步更新已归档或已恢复的会话。
    items: messages.value.map((m) => m.pending ? m : {
      ...m,
      streaming: false,
      aborted: m.aborted || m.streaming || m.id === activeAsstId.value,
    }),
  }
  archive.value = [t, ...archive.value.filter((v) => v.key !== threadKey)]
}
function resume(t?: Thread) {
  if (working.value) return
  stash()
  if (t) {
    threadKey = t.key
    messages.value = t.items
    chatId.value = t.id
    category.value = t.category
    message.value = t.draft
    seq = Math.max(seq, ...t.items.map((m) => m.id))
    if (availableModes.value.some((m) => m.id === t.mode)) chooseMode(t.mode)
    sessionEpoch.value++
    extractDraft.value = t.extractDraft
    agentPanel.value = false
    agentId.value = t.agent
    scrollToBottom(true)
  } else {
    threadKey = Symbol()
    clearAll()
    message.value = ''
    category.value = ''
  }
  opened.value = false
}
async function rate(m: ChatMsg, good: boolean) {
  const question = String(m.src?.message || '')
  if (question.length > 2000) {
    m.failure = '问题超过反馈长度限制，请在知识反馈页手动摘录。'
    return
  }
  if (m.pending || m.vote || !question) return
  const { signal } = feedback
  m.pending = 'confirming'
  try {
    if (!(await ask('将本次问题与评价发送到租户知识反馈收件箱。请确认问题不含敏感信息。', '提交反馈')) || signal.aborted)
      return
    m.pending = 'sending'
    m.failure = ''
    m.feedbackKey ??= requestUuid()
    await submitFeedback(
      {
        question,
        reason: good ? 'HELPFUL' : 'NO_ANSWER',
        comment: '对话评价',
        documentId: null,
        idempotencyKey: m.feedbackKey + (good ? 'a' : 'b'),
      },
      session.runContext(signal),
    )
    if (!signal.aborted) m.vote = good ? '有帮助' : '未解决'
  } catch (e) {
    if (!signal.aborted) m.failure = humanizeError(e) + ' 重试相同评价会沿用原提交编号。'
  } finally {
    m.pending = undefined
  }
}
onUnmounted(stash)
async function editQuestion(text: string) {
  if (message.value.trim() && !(await ask('替换编辑框里的草稿？', '替换草稿'))) return
  message.value = text
  void nextTick(() => document.querySelector<HTMLTextAreaElement>('.chat__textarea')?.focus())
}
async function confirmClear() {
  if (await ask('清空当前对话中的全部消息？此操作无法撤销。', '清空对话')) clearAll()
}
function clearAll(): void {
  agentRequest.abort()
  archive.value = archive.value.filter((t) => t.key !== threadKey)
  threadKey = Symbol()
  run.abort()
  messages.value = []
  readingEarlier.value = false
  activeAsstId.value = null
  extractDraft.value = ''
  agentPanel.value = false
  agentId.value = ''
  // 清空即开新会话：换 chatId，服务端对话记忆随之隔离（旧会话不再被带入）。
  // sessionEpoch 保证即使 chatId 碰巧相同（测试 stub UUID）也会重置工具面板。
  chatId.value = newChatId()
  sessionEpoch.value += 1
}

function applyStarter(text: string): void {
  message.value = text
  void nextTick(() => document.querySelector<HTMLTextAreaElement>('.chat__textarea')?.focus())
}

async function extractFrom(text: string, event: MouseEvent) {
  const before = extractDraft.value
  const source = threadKey
  if (before.trim() && before !== text) {
    const accepted = await ask('用这条回答替换待抽取文本？已编辑的草稿会被覆盖。', '替换工单草稿', {
      trigger: event.currentTarget,
    })
    if (!accepted || source !== threadKey || before !== extractDraft.value) return
  }
  // 重复点击同一条回答也要重新打开工具，仅带入文本，由用户核对后另行提交。
  extractDraft.value = text
  await tools.value?.openExtraction()
}

const extractCap = computed(() => catalog.capabilityById('chat.extract'))
const memGetCap = computed(() => catalog.capabilityById('memory.profile.get'))
const memClearCap = computed(() => catalog.capabilityById('memory.profile.clear'))
const cacheCap = computed(() => catalog.capabilityById('chat.cache.clear'))

const starters = computed(() => {
  const cap = activeCap.value
  if (!cap?.examples?.length) return []
  const out: { label: string; message: string }[] = []
  for (const ex of cap.examples) {
    const body = tryParseJson(ex.body)
    if (!body || typeof body !== 'object') continue
    const msg = (body as Record<string, unknown>).message
    if (typeof msg === 'string' && msg.trim()) out.push({ label: ex.label, message: msg })
  }
  return out.slice(0, 3)
})
function onComposerKey(e: KeyboardEvent): void {
  const action = executionShortcut(e, working.value)
  if (action === 'run') void send()
  if (action === 'stop') stop()
}

// ── 导出对话 ──
function exportMarkdown(): void {
  if (!messages.value.length) return
  const blocks = messages.value.map((m) => {
    const who =
      m.role === 'user'
        ? '**你**'
        : m.role === 'assistant'
          ? `**助手**${m.mode ? ` · ${m.mode}` : ''}`
          : '**系统**'
    return `${who}\n\n${m.text}`
  })
  downloadText(`chat-${Date.now()}.md`, blocks.join('\n\n---\n\n'), 'text/markdown')
}
function exportJson(): void {
  if (!messages.value.length) return
  const payload = messages.value.map((m) => ({
    role: m.role,
    mode: m.mode,
    text: m.text,
    elapsedMs: m.elapsedMs,
    traceId: m.traceId,
  }))
  downloadText(`chat-${Date.now()}.json`, JSON.stringify(payload, null, 2), 'application/json')
}

// 状态条：取最近一条已定稿助手消息的耗时 / traceId（无则不显示——诚实）。
const lastAssistant = computed(() =>
  [...messages.value].reverse().find((m) => m.role === 'assistant' && !m.streaming),
)

onUnmounted(() => run.abort())
</script>

<template>
  <!-- 非会话能力（如结构化抽取 / 画像读写深链）→ 通用运行器 -->
  <CapabilityRunner v-if="delegateToRunner && selectedCap" :key="selectedCap.id" :cap="selectedCap" />

  <EmptyState
    v-else-if="capId && !selectedCap"
    variant="error"
    title="能力不存在"
    :description="`对话模块下未找到能力「${capId}」。`"
  />

  <EmptyState
    v-else-if="!activeCap"
    variant="error"
    title="对话能力不可用"
    description="未在目录中找到任何 chat.* 对话能力。"
  />

  <div v-else class="chat">
    <div class="chat__top">
      <div class="chat-bar">
        <h1 class="chat-heading">智能对话</h1>
        <button class="btn btn--ghost" :disabled="working" @click="showThreads">会话记录</button>
        <button class="btn btn--ghost" :disabled="working" @click="resume()">新会话</button>
        <button class="btn btn--ghost" @click="duel = true">模型对比</button>
        <details ref="moreMenu" class="chat-more" @toggle="syncMenu" @keydown.esc.stop.prevent="closeMore(true)">
          <summary aria-label="导出与清空会话">···</summary>
          <div>
            <p class="chat__session" aria-label="当前会话">
              <span>会话</span>
              <code :title="chatId">{{ chatId }}</code>
            </p>

            <button
              type="button"
              class="btn btn--ghost btn--sm"
              :disabled="!messages.length"
              title="导出为 Markdown"
              @click="closeMore(true); exportMarkdown()"
            >
              导出 Markdown
            </button>
            <button
              type="button"
              class="btn btn--ghost btn--sm"
              :disabled="!messages.length"
              title="导出为 JSON"
              @click="closeMore(true); exportJson()"
            >
              导出 JSON
            </button>
            <button
              type="button"
              class="btn btn--ghost btn--sm"
              :disabled="!messages.length"
              @click="closeMore(true); confirmClear()"
            >
              清空
            </button>
          </div>
        </details>
      </div>
      <Drawer wide v-if="duel" title="模型对比" @close="duel = false"><ModelDuel open /></Drawer>
      <Drawer v-if="opened" title="会话记录" @close="opened = false"
        ><div class="stack">
          <p>仅保留在当前工作台会话。刷新或切换身份后清空。</p>
          <input aria-label="搜索会话" type="search" v-model="term" placeholder="搜索标题、分组、消息" />
          <select aria-label="按分组筛选" v-model="filter">
            <option value="">全部分组</option>
            <option v-for="g in new Set(archive.map((t) => t.group).filter(Boolean))" :key="g">
              {{ g }}
            </option>
          </select>
          <PagedList :rows="threads" label="会话" v-slot="{ items }"
            ><section v-for="t in items" :key="t.key" class="stack box">
              <input aria-label="会话标题" v-model="t.title" maxlength="80" /><input
                aria-label="会话分组"
                v-model="t.group"
                maxlength="32"
                placeholder="输入分组"
              />
              <div class="row">
                <button class="link" @click="resume(t)">继续会话 · {{ t.items.length }} 条</button>
                <button class="link" @click="t.pinned = !t.pinned">
                  {{ t.pinned ? '取消置顶' : '置顶' }}
                </button>
                <button
                  v-if="t.key !== threadKey"
                  class="link"
                  @click="archive = archive.filter((a) => a.key !== t.key)"
                >
                  移出记录
                </button>
              </div>
            </section></PagedList
          >
          <p v-if="!threads.length">没有匹配的会话</p>
        </div></Drawer
      >
      <!-- 统一模式选择器（分段） -->
      <div ref="rail" class="chat__rail" role="tablist" aria-label="对话模式" @keydown="moveSelection">
        <button
          v-for="m in availableModes"
          :key="m.id"
          type="button"
          role="tab"
          class="chat__mode"
          :class="{ active: m.id === modeId, 'is-off': m.cap.state === 'flag-off' }"
          :aria-selected="m.id === modeId"
          :tabindex="m.id === modeId ? 0 : -1"
          :disabled="working"
          :title="m.cap.state === 'flag-off' ? `未启用：需开启 ${m.cap.featureFlag}` : m.cap.description"
          @click="chooseMode(m.id)"
          :id="'mode-' + m.id"
          aria-controls="chat-mode-info"
        >
          <span class="chat__mode-icon" aria-hidden="true" />
          <span class="chat__mode-label">{{ m.label }}</span>
          <span v-if="m.cap.state === 'flag-off'" class="chat__mode-flag">未启用</span>
        </button>
      </div>

      <p v-if="activeCap" id="chat-mode-info" class="chat__hint" role="tabpanel" :aria-labelledby="'mode-' + modeId">
        <code>{{ activeCap.method }} {{ activeCap.path }}</code>
        <button
          v-if="modeId === 'chat.memory' && memGetCap"
          type="button"
          class="btn btn--sm"
          @click="tools?.openMemory()"
        >
          管理记忆
        </button>
        <a v-if="modeId === 'chat.memory'" :href="memoryHref" target="_blank" rel="noopener">记忆中心</a>
        <span class="chat__hint-desc">{{ activeCap.description }}</span>
      </p>
    </div>

    <div
      class="chat__transcript"
      ref="transcriptEl"
      role="log"
      aria-label="对话消息"
      :aria-busy="working"
      tabindex="0"
      @scroll.passive="updateReadingPosition"
    >
      <EmptyState
        v-if="!messages.length"
        variant="empty"
        icon="✦"
        title="开始对话"
        :description="starters.length ? '输入问题，或先选择一个示例。示例只会填入草稿。' : '在下方输入问题，开始本次对话。'"
      >
        <div v-if="starters.length && !message.trim()" class="chat__starters" aria-label="目录示例">
          <button
            v-for="s in starters"
            :key="s.label"
            type="button"
            class="chat__starter"
            @click="applyStarter(s.message)"
          >
            {{ s.label }}
          </button>
        </div>
      </EmptyState>

      <div
        v-for="m in messages"
        :key="m.id"
        class="msg"
        :class="[`msg--${m.role}`, { 'msg--error': m.error, 'msg--streaming': m.streaming }]"
      >
        <span class="msg__role" :data-role="m.role">
          <template v-if="m.role === 'assistant'">
            <span class="msg__avatar" aria-hidden="true">🤖</span> 助手
            <span v-if="m.mode" class="msg__mode">{{ m.mode }}</span>
          </template>
          <template v-else-if="m.role === 'user'">你</template>
          <template v-else>系统</template>
        </span>

        <div class="msg__bubble">
          <!-- 助手：定稿后渲染 markdown（已消毒）；流式 / 未定稿显示纯文本 -->
          <div v-if="m.role === 'assistant' && m.html && !m.streaming" class="msg__md" v-html="m.html" />
          <template v-else>
            <span v-if="m.text" class="msg__text">{{ m.text }}</span>
            <span v-else-if="m.streaming" class="msg__typing">等待响应…</span>
          </template>
          <span v-if="m.streaming && m.text" class="msg__cursor" aria-hidden="true">▋</span>
        </div>

        <details v-for="s in m.sources" :key="s.document + ':' + s.segment" class="chat__hint">
          <summary>
            检索参考 · {{ s.title || s.document }} · 片段 {{ s.segment }}
            {{ s.version ? ' · v' + s.version : '' }}
          </summary>
          <p style="white-space: pre-wrap">{{ s.excerpt }}</p>
          <RouterLink :to="{ path: '/m/rag/rag.documents.list', query: { doc: s.document } }"
            >查看文档信息</RouterLink
          >
        </details>
        <div v-if="m.memoryReferences?.length" class="chat__hint">
          本轮召回
          <a
            v-for="id in m.memoryReferences"
            :key="id"
            :href="`/memories?record=${id}`"
            target="_blank"
            rel="noopener"
            >#{{ id }} 查看与纠正</a
          >
        </div>
        <div v-if="m.memoryNotice" class="chat__hint">
          {{ m.memoryNotice }}
          <button type="button" class="btn btn--sm" @click="tools?.openMemory()">查看记忆</button>
        </div>

        <button v-if="m.role === 'user'" class="msg__act" :disabled="working" @click="editQuestion(m.text)">
          编辑后重发
        </button>
        <div v-if="m.role === 'assistant' && !m.streaming && m.text" class="msg__actions">
          <div v-if="m.src?.message && !m.error && !m.aborted" class="msg__rating">
            <small v-if="m.vote" role="status">已反馈 · {{ m.vote }}</small>
            <small v-else-if="m.pending === 'sending'" role="status">正在提交评价…</small>
            <template v-else>
              <button class="msg__act" :disabled="!!m.pending" @click="rate(m, true)">有帮助</button>
              <button class="msg__act" :disabled="!!m.pending" @click="rate(m, false)">未解决</button>
            </template>
            <small v-if="m.failure && !m.pending" class="vote-error" role="alert">{{ m.failure }}</small>
          </div>
          <div class="msg__reuse">
            <CopyButton :text="m.text" compact label="复制" />
            <button
              type="button"
              class="msg__act"
              :disabled="working || !activeGate.allowed || !m.src"
              title="用当前入参重新生成"
              @click="regenerate(m)"
            >
              重新生成
            </button>
            <button
              v-if="extractCap"
              type="button"
              class="msg__act"
              title="把本条消息送入结构化抽取"
              @click="extractFrom(m.text, $event)"
            >
              抽取工单
            </button>
          </div>
        </div>
      </div>
    </div>

    <div v-if="readingEarlier && messages.length" class="chat__jump">
      <button class="btn btn--ghost" @click="jumpToLatest">回到最新消息 ↓</button>
    </div>

    <div class="chat__options">
      <ChatToolsPanel
        ref="tools"
        :chat-id="chatId"
        :session-epoch="sessionEpoch"
        :extract-cap="extractCap"
        :mem-get-cap="memGetCap"
        :mem-clear-cap="memClearCap"
        :cache-cap="cacheCap"
        v-model:extract-text="extractDraft"
      />
      <button
        type="button"
        class="chat__params-toggle"
        aria-label="参数（chatId · 类目）"
        :aria-expanded="showParams"
        @click="showParams = !showParams"
      >
        <span class="chat__chevron" :class="{ 'is-open': showParams }" aria-hidden="true">▸</span>
        <span>参数<span class="chat__option-note">（chatId · 类目）</span></span>
      </button>
      <div v-show="showParams" class="chat__params">
        <label>
          chatId
          <input
            v-model="chatId"
            class="chat__param-input"
            type="text"
            placeholder="default"
            title="本会话的 chatId（对话记忆按此隔离）。默认每个浏览器会话唯一；手动改写可复用/切换会话，「清空对话」会自动换新。"
          />
        </label>
        <label>
          类目(可选)
          <input v-model="category" class="chat__param-input" type="text" placeholder="policy" />
        </label>
      </div>

      <details
        class="agent-query"
        :open="agentPanel"
        @toggle="agentPanel = ($event.target as HTMLDetailsElement).open"
      >
        <summary aria-label="向智能体单独提问 · 查看检索片段">
          向智能体单独提问<span class="chat__option-note"> · 查看检索片段</span>
        </summary>
        <div v-if="agentPanel" class="work stack chat-agent">
          <AssetPicker kind="agent" label="已发布智能体" empty="选择智能体" v-model="agentId" />
          <button
            class="btn btn--ghost"
            :disabled="working || !agentId || !message.trim() || message.trim().length > 4000"
            @click="consult(agentId, message.trim())"
          >
            将输入框问题发给智能体
          </button>
          <small>最多 4000 字。下方发送键仍使用对话模式。检索参考仅表示模型收到的资料。</small>
        </div>
      </details>
      <div v-if="lastAssistant && (lastAssistant.elapsedMs || lastAssistant.traceId)" class="chat__status">
        <span v-if="lastAssistant.elapsedMs" class="chat__status-item">{{ lastAssistant.elapsedMs }} ms</span>
        <span
          v-if="lastAssistant.traceId"
          class="chat__status-item"
          :title="`X-Trace-Id: ${lastAssistant.traceId}`"
        >
          trace {{ lastAssistant.traceId.slice(0, 8) }}{{ lastAssistant.traceId.length > 8 ? '…' : '' }}
        </span>
      </div>
    </div>

    <footer class="chat__composer">
      <p v-if="!activeGate.allowed && activeGate.reason" class="chat__gate" role="status">
        {{ activeGate.reason }}
      </p>
      <p v-else-if="activeGate.hint" class="chat__gate chat__gate--hint" role="status">
        {{ activeGate.hint }}
      </p>

      <div class="chat__input-row">
        <textarea
          v-model="message"
          class="form-control chat__textarea"
          aria-label="输入消息"
          rows="2"
          placeholder="输入消息，⌘/Ctrl+Enter 发送…"
          @keydown="onComposerKey"
        />
        <div class="chat__btns">
          <button v-if="working" type="button" class="btn btn--danger" @click="stop">停止</button>
          <button v-else type="button" class="btn btn--primary chat__send" :disabled="!canSend" @click="send">
            发送 ⌘⏎
          </button>
        </div>
      </div>
    </footer>
  </div>
</template>

<style scoped>
.chat-bar {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  position: relative;
}
.chat-bar button,
.chat-more summary {
  padding: var(--space-2) var(--space-3);
  font-size: var(--fs-sm);
}
.chat-more {
  margin-left: auto;
}
.chat-more summary {
  cursor: pointer;
  list-style: none;
  font-size: var(--type-touch);
}
.chat-more div {
  position: absolute;
  right: 0;
  top: calc(100% + var(--space-1));
  display: grid;
  gap: var(--space-2);
  z-index: var(--z-popover);
  padding: var(--space-3);
  width: min(var(--popover-max), 100%);
  max-height: calc(100dvh - var(--header-h) - var(--nav-touch-min) - var(--space-4) - var(--safe-top) - var(--safe-bottom));
  overflow: auto;
  overscroll-behavior: contain;
  background: var(--surface);
  box-shadow: var(--shadow);
  border: 1px solid var(--border);
  border-radius: var(--radius);
}
.chat-more[open] summary {
  background: var(--primary-soft);
  color: var(--primary);
  border-radius: var(--radius-sm);
}
.chat-more button {
  min-height: var(--unit-36);
}
.chat-more button:last-child:enabled {
  color: var(--danger);
  border-color: var(--danger-border);
}
.chat__jump {
  display: flex;
  justify-content: center;
  padding-block: var(--space-1);
  background: var(--surface-2);
  border-top: 1px solid var(--border);
}
.chat-more code {
  min-width: 0;
  max-height: var(--unit-56);
  overflow: auto;
  overflow-wrap: anywhere;
}
.chat__session span {
  flex: none;
}
@media (max-height: 480px) {
  .chat-more div {
    padding: var(--space-2);
    gap: var(--space-1);
  }
  .chat-more code {
    max-height: var(--unit-40);
  }
}
@media (min-width: 480px) and (max-height: 480px) {
  .chat-more div {
    width: fit-content;
    max-width: 100%;
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
  .chat__session {
    grid-column: 1 / -1;
    min-width: 0;
  }
}
.chat-agent {
  padding: var(--space-2);
  display: grid;
  gap: var(--space-2);
  max-height: 35dvh;
  overflow: auto;
}
.chat-agent :deep(fieldset) {
  min-width: 0;
  border: 0;
  padding: 0;
}
.agent-query {
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
.agent-query > summary {
  cursor: pointer;
  min-block-size: var(--control-h-sm);
  align-content: center;
  padding-block: var(--space-1);
}
.chat {
  display: flex;
  flex-direction: column;
  flex: 1 1 auto;
  min-height: 0;
  max-width: var(--content-max);
  margin: 0 auto;
  width: 100%;
  padding: var(--space-5) var(--space-5) 0;
}
.chat__top {
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}
.chat__session {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin: 0;
  font-size: var(--fs-xs);
  color: var(--text-subtle);
}
.chat__session code {
  font-family: var(--font-mono);
  padding: var(--unit-2) var(--unit-6);
  background: var(--surface-2);
  border-radius: var(--radius-sm);
}
.chat__starters {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: var(--space-2);
  margin-top: var(--space-3);
}
.chat__starter {
  padding: var(--unit-6) var(--space-3);
  font-size: var(--fs-sm);
  color: var(--text-muted);
  background: var(--glass-bg);
  border: 1px solid var(--glass-border);
  border-radius: var(--radius-pill);
  cursor: pointer;
}
.chat__starter:hover {
  color: var(--text);
  border-color: var(--primary-border);
}

/* 模式分段选择器 */
.chat__rail {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
.chat__mode {
  display: inline-flex;
  align-items: center;
  gap: var(--unit-6);
  padding: var(--unit-6) var(--space-3);
  font-size: var(--fs-sm);
  font-weight: var(--fw-medium);
  color: var(--text-muted);
  background: var(--glass-bg);
  border: 1px solid var(--glass-border);
  border-radius: var(--radius-pill);
  cursor: pointer;
  transition:
    color var(--dur) var(--ease),
    background var(--dur) var(--ease),
    border-color var(--dur) var(--ease),
    box-shadow var(--dur) var(--ease);
}
.chat__mode:hover:not(:disabled) {
  color: var(--text);
  border-color: var(--primary-border);
}
.chat__mode.active {
  color: var(--primary);
  background: var(--primary-soft);
  border-color: var(--primary);
  box-shadow: var(--glow-primary);
}
.chat__mode:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.chat__mode:focus-visible {
  outline: none;
  box-shadow: 0 0 0 3px var(--primary-border);
}
.chat__mode-flag {
  font-size: var(--fs-xs);
  font-weight: var(--fw-bold);
  padding: 0 var(--unit-6);
  border-radius: var(--radius-sm);
  color: var(--neutral);
  background: var(--neutral-soft);
  border: 1px solid var(--neutral-border);
}
.chat__mode.is-off .chat__mode-label {
  color: var(--text-subtle);
}

.chat__hint {
  display: flex;
  align-items: baseline;
  gap: var(--space-3);
  flex-wrap: wrap;
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
.chat__hint code {
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
  background: var(--surface-2);
  padding: var(--unit-2) var(--unit-6);
  border-radius: var(--radius-sm);
}
.msg .chat__hint {
  overflow-wrap: anywhere;
}
.chat__hint-desc {
  min-width: 0;
}

/* 回看只滚动消息，短屏或工具展开时允许外层工作区自然滚动。 */
.chat__transcript {
  flex: 1;
  min-height: var(--empty-min);
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  padding: var(--space-4) 0;
}
.chat__transcript:has(> .empty) {
  min-height: clamp(calc(3 * var(--nav-touch-min)), 25dvh, var(--empty-min));
}
.msg {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  max-width: 82%;
  min-width: 0;
}
.msg--user {
  align-self: flex-end;
  align-items: flex-end;
}
.msg--assistant {
  align-self: flex-start;
}
.msg--system {
  align-self: center;
  max-width: 92%;
  align-items: center;
}
.msg__role {
  display: inline-flex;
  align-items: center;
  gap: var(--unit-6);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
}
.msg__avatar {
  font-size: var(--fs-sm);
}
.msg__mode {
  font-size: var(--fs-xs);
  padding: 0 var(--unit-6);
  border-radius: var(--radius-pill);
  color: var(--stream);
  background: var(--stream-soft);
  border: 1px solid var(--stream-border);
}
.msg__bubble {
  position: relative;
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-lg);
  font-size: var(--fs-base);
  line-height: var(--lh-relaxed);
  word-break: break-word;
}
.msg__text {
  white-space: pre-wrap;
}
/* 用户气泡：主渐变实底 + 白字 + 光晕 */
.msg--user .msg__bubble {
  background: var(--gradient-primary);
  color: var(--primary-fg);
  border-bottom-right-radius: var(--radius-sm);
  box-shadow: var(--glow-primary);
}
/* 助手气泡：玻璃强底 + 边框（不叠 blur，性能护栏） */
.msg--assistant .msg__bubble {
  background: var(--glass-bg-strong);
  border: 1px solid var(--glass-border);
  color: var(--text);
  border-bottom-left-radius: var(--radius-sm);
  box-shadow: var(--shadow-sm);
}
/* 流式中：青色 inset 描边（复用 SseConsole 语汇） */
.msg--assistant.msg--streaming .msg__bubble {
  box-shadow: inset 0 0 0 1px var(--stream-border);
}
/* 系统 / 护栏：warning 玻璃条 */
.msg--system .msg__bubble {
  background: var(--warning-soft);
  color: var(--warning);
  border: 1px solid var(--warning-border);
  font-size: var(--fs-sm);
  text-align: center;
}
.msg--error .msg__bubble {
  background: var(--danger-soft);
  color: var(--danger);
  border: 1px solid var(--danger-border);
}
.msg__typing {
  color: var(--text-subtle);
}
.msg__cursor {
  color: var(--stream-strong);
  text-shadow: 0 0 8px var(--stream-strong);
  animation: chat-blink 1s step-end infinite;
}
@keyframes chat-blink {
  50% {
    opacity: 0;
  }
}

/* markdown 渲染（已消毒 HTML） */
.msg__md :deep(p) {
  margin: 0 0 var(--space-2);
}
.msg__md :deep(p:last-child) {
  margin-bottom: 0;
}
.msg__md :deep(ul),
.msg__md :deep(ol) {
  margin: var(--space-2) 0;
  padding-left: var(--unit-20);
}
.msg__md :deep(li) {
  margin: var(--unit-2) 0;
}
.msg__md :deep(code) {
  font-family: var(--font-mono);
  font-size: var(--type-inline-code);
  padding: var(--unit-2) var(--unit-6);
  border-radius: var(--radius-sm);
  background: rgba(127, 127, 127, 0.16);
}
.msg__md :deep(pre) {
  margin: var(--space-2) 0;
  padding: var(--space-3);
  overflow-x: auto;
  border-radius: var(--radius);
  background: var(--code-bg);
  border: 1px solid var(--code-border);
}
.msg__md :deep(pre code) {
  padding: 0;
  background: none;
  font-size: var(--fs-xs);
  line-height: 1.6;
}
.msg__md :deep(table) {
  border-collapse: collapse;
  margin: var(--space-2) 0;
  font-size: var(--fs-sm);
  display: block;
  overflow-x: auto;
}
.msg__md :deep(th),
.msg__md :deep(td) {
  border: 1px solid var(--border);
  padding: var(--space-1) var(--unit-10);
  text-align: left;
}
.msg__md :deep(th) {
  background: var(--surface-2);
  font-weight: var(--fw-semibold);
}
.msg__md :deep(a) {
  color: var(--primary);
  text-decoration: underline;
}
.msg__md :deep(blockquote) {
  margin: var(--space-2) 0;
  padding-left: var(--space-3);
  border-left: 3px solid var(--border-strong);
  color: var(--text-muted);
}

/* 评价与复用分别成组，窄屏整组换行。键盘和触屏无需悬停就能找到操作。 */
.msg__actions,
.msg__rating,
.msg__reuse {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
.msg__actions {
  column-gap: var(--work-group-gap);
}
.vote-error {
  flex-basis: 100%;
  color: var(--danger);
  overflow-wrap: anywhere;
}
.msg__act {
  padding: var(--unit-2) var(--space-2);
  font-size: var(--fs-xs);
  font-weight: var(--fw-semibold);
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
}
.msg__act:hover:not(:disabled) {
  color: var(--text);
  background: var(--surface-3);
}
.msg__act:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

/* 同组入口并排，展开的内容获得完整阅读宽度。 */
.chat__options {
  flex: none;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--work-gap) var(--work-group-gap);
  border-top: 1px solid var(--border);
}
.chat__options > * {
  min-width: 0;
}
.chat__options > .chat__tools:has(> [aria-expanded="true"]),
.chat__params,
.agent-query[open] {
  flex-basis: 100%;
}
.chat__params-toggle {
  display: inline-flex;
  align-items: center;
  gap: var(--unit-6);
  padding: var(--space-1) 0;
  font-size: var(--fs-sm);
  color: var(--text-muted);
  background: none;
  border: none;
  cursor: pointer;
}
.chat__chevron {
  color: var(--text-subtle);
  transition: transform var(--dur) var(--ease);
}
.chat__chevron.is-open {
  transform: rotate(90deg);
}
/* 消息区弹性占满余高，输入区随内容排布，避免在矮视口遮住消息。 */
.chat__composer {
  flex-shrink: 0;
  margin-top: var(--space-2);
  padding: var(--space-3) var(--space-4) calc(var(--space-4) + var(--safe-bottom));
  border: 1px solid var(--glass-border);
  border-bottom: none;
  border-top-left-radius: var(--radius-lg);
  border-top-right-radius: var(--radius-lg);
  background: var(--glass-bg-strong);
  -webkit-backdrop-filter: blur(var(--glass-blur-strong)) saturate(1.4);
  backdrop-filter: blur(var(--glass-blur-strong)) saturate(1.4);
  box-shadow: var(--shadow-glass);
}
.chat__gate {
  margin-bottom: var(--space-2);
  font-size: var(--fs-sm);
  color: var(--warning);
}
.chat__gate--hint {
  color: var(--text-muted);
}
.chat__params {
  display: flex;
  gap: var(--space-4);
  flex-wrap: wrap;
  margin-bottom: var(--space-2);
  font-size: var(--fs-xs);
  color: var(--text-muted);
}
.chat__params label {
  display: inline-flex;
  min-width: 0;
  max-width: 100%;
  align-items: center;
  gap: var(--unit-6);
}
.chat__param-input {
  min-width: 0;
  width: var(--field-medium);
  padding: var(--space-1) var(--space-2);
  font-size: var(--fs-xs);
  color: var(--text);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
}
.chat__input-row {
  display: flex;
  gap: var(--space-3);
  align-items: flex-end;
}
.chat__textarea {
  min-width: 0;
  flex: 1;
  resize: vertical;
}
.chat__btns {
  display: flex;
  flex-direction: column;
  gap: var(--unit-6);
}
.chat__send {
  white-space: nowrap;
}
.chat__status {
  display: flex;
  flex-wrap: wrap;
  gap: var(--work-gap);
  margin-inline-start: auto;
  overflow-wrap: anywhere;
  font-size: var(--fs-xs);
  color: var(--text-subtle);
  font-family: var(--font-mono);
}

/* 手机档：模式 chips 单行横滚、气泡放宽、参数输入弹性化 */
@media (max-width: 640px) {
  .chat {
    padding: var(--unit-10) var(--unit-10) 0;
  }
  .chat-bar {
    gap: var(--space-1);
  }
  .chat-bar button,
  .chat-more summary {
    padding: var(--space-2) var(--space-2);
  }
  .chat__top .chat__hint-desc {
    display: none;
  }
  .chat__composer {
    margin-top: 0;
    padding: var(--unit-10) var(--unit-10) calc(var(--unit-10) + var(--safe-bottom));
  }
  .chat__rail {
    flex-wrap: nowrap;
    overflow-x: auto;
    -webkit-overflow-scrolling: touch;
    padding: var(--space-1);
  }
  .chat__mode {
    flex-shrink: 0;
  }
  .msg {
    max-width: 92%;
  }
  .chat__param-input {
    width: auto;
    flex: 1 1 var(--field-short);
  }
  .chat__params label {
    flex: 1 1 auto;
  }
}
@media (max-width: 640px), (max-height: 480px) {
  .chat__option-note { display: none; }
}
@media (max-height: 640px) {
  .chat__top {
    gap: var(--space-2);
  }
  .chat__transcript {
    padding-block: var(--space-2);
  }
  .chat__transcript :deep(.empty) {
    flex: none;
    min-height: 0;
    padding: 0;
  }
  .msg__bubble {
    padding: var(--space-2) var(--space-3);
  }
  .chat__starters {
    margin-top: 0;
  }
  .chat__composer {
    margin-top: 0;
    padding: var(--space-2) var(--space-2) calc(var(--space-2) + var(--safe-bottom));
  }
  .chat__textarea {
    min-height: var(--unit-56);
    padding-block: var(--space-1);
  }
}
/* 触屏：消息操作按钮触控目标抬升；参数输入 16px 防 iOS 聚焦缩放 */
@media (pointer: coarse) {
  .msg__act {
    min-height: var(--control-h-sm);
    padding: var(--space-1) var(--unit-10);
  }
  .chat__param-input {
    font-size: var(--type-touch);
  }
}

@media (prefers-reduced-motion: reduce) {
  .chat__mode,
  .chat__chevron {
    transition: none;
  }
  .msg__cursor {
    animation: none;
  }
}
</style>
