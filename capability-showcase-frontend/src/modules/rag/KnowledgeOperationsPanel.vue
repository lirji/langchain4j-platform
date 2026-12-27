<script setup lang="ts">
import { useWorkspacePermissions } from '../work/permissions'
const { can: canAccess } = useWorkspacePermissions()
import { beijingTime } from '../../utils/beijingTime'
import PagedList from '../_shared/PagedList.vue'
import { computed, inject, nextTick, onUnmounted, ref, watch } from 'vue'
import { matchedRouteKey, onBeforeRouteLeave, onBeforeRouteUpdate } from 'vue-router'
import { useConfirmation, usePendingChanges } from '../work/confirmation'
import { requestUuid } from '../../utils/requestUuid'
import DraftComparison from './DraftComparison.vue'
import DraftSegments from '../work/DraftSegments.vue'
import WorkbenchSection from '../_shared/WorkbenchSection.vue'
import InfoNote from '../_shared/InfoNote.vue'
import './rag-governance.css'
import { useSessionStore } from '../../stores/session'
import { useKnowledgeScope } from './useKnowledgeScope'
import { ApiError, humanizeError, isAbortError } from '../../api/errors'
import * as api from '../../api/knowledgeOperations'
import type { RunContext } from '../../types/api'
const props = defineProps<{ query?: string }>()
const session = useSessionStore()
const busy = ref(false), error = ref(''), notice = ref(''), opened = ref(false)
const question = ref(''), comment = ref(''), documentId = ref(''), reason = ref<api.FeedbackReason>('NO_ANSWER')
const feedbacks = ref<api.Feedback[]>([]), candidates = ref<api.Candidate[]>([])
const inboxReason=ref<api.FeedbackReason | ''>('')
const inboxSearch=ref('')
const moreFeedback=ref(false)
const cursors=ref<string[]>([])
// 仅合并空白和大小写差异，保留原始反馈供修订时精确关联。
const normalizeQuestion=(s:string)=>s.trim().replace(/\s+/g,' ').toLowerCase()
const groups=computed(()=>{
  const grouped=new Map<string,api.Feedback[]>()
  const term=normalizeQuestion(inboxSearch.value)
  for(const row of feedbacks.value){
    if(inboxReason.value && row.input.reason!==inboxReason.value)continue
    const key=normalizeQuestion(row.input.question)
    if(!key.includes(term))continue
    const list=grouped.get(key)??[]
    list.push(row)
    grouped.set(key,list)
  }
  return [...grouped.values()].sort((a,b)=>b.length-a.length)
})
const baseline=ref<api.Candidate|null>(null)
const selected = ref<api.Candidate | null>(null), history = ref<api.OperationAudit[]>([])
const summary = ref<Partial<Record<api.FeedbackReason, number>> | null>(null)
const title = ref(''), content = ref(''), category = ref(''), feedbackId = ref<string | null>(null)
const checks = ref<api.KnowledgeCheck[]>([{ question: '', requiredText: '' }]), editing = ref(false)
const ask = useConfirmation()
const editor = ref<HTMLFormElement>()
const feedbackArea = ref<HTMLElement>()
const detail = ref<HTMLElement>()
const saving = ref(false)
const needsRefresh = ref(false)
const editBase = ref<api.Candidate | null>(null)
const initialDraft = ref('')
const draft = computed<api.KnowledgeDraft>(() => ({
  title: title.value, content: content.value, category: category.value || null,
  checks: checks.value.map(c => ({ question: c.question, requiredText: c.requiredText })),
}))
const dirty = computed(() => editing.value && initialDraft.value !== JSON.stringify(draft.value))
const conflict = computed(() => !!editBase.value && editBase.value.version !== selected.value?.version)
const canSave = computed(() => !busy.value && !needsRefresh.value && !conflict.value && editing.value &&
  (!editBase.value || (editable.value && selected.value?.id === editBase.value.id)))
function discard() {
  return !saving.value && (!dirty.value || ask('离开将放弃「' + (title.value || '未命名草稿') + '」的未保存修改，确定继续？', '放弃修改'))
}
usePendingChanges(() => dirty.value || saving.value)
if (inject(matchedRouteKey, null)) {
  onBeforeRouteLeave(discard)
  onBeforeRouteUpdate((to, from) => to.path === from.path || discard())
}
function reveal(target: typeof feedbackArea, position: ScrollLogicalPosition = 'nearest') {
  void nextTick(() => {
    target.value?.focus({ preventScroll: true })
    target.value?.scrollIntoView?.({ block: position, inline: 'nearest' })
  })
}
let sequence = 0, controller: AbortController | undefined
// 每个请求意图保留幂等键；未知响应重试不创建第二条记录，输入改变则视为新意图。
const intents = new Map<string, { fingerprint: string; key: string }>()
function key(kind: string, payload: unknown) {
  const fingerprint = JSON.stringify(payload), old = intents.get(kind)
  if (old?.fingerprint === fingerprint) return old.key
  const value = requestUuid(); intents.set(kind, { fingerprint, key: value }); return value
}
function reset() { assignee.value='';
  sequence++; controller?.abort(); busy.value = false; opened.value = false; error.value = ''; notice.value = ''
  cursors.value=[];moreFeedback.value=false; inboxSearch.value=''; inboxReason.value=''
  baseline.value=null
  feedbacks.value = []; candidates.value = []; selected.value = null; history.value = []; summary.value = null
  question.value = ''; comment.value = ''; documentId.value = ''; reason.value = 'NO_ANSWER'; intents.clear(); clearDraft()
}
watch(useKnowledgeScope(), reset, { flush: 'sync' })
onUnmounted(reset)
async function run<T>(operation: (ctx: RunContext) => Promise<T>, apply: (value: T) => void) {
  if (busy.value) return
  const seq = ++sequence; controller?.abort(); controller = new AbortController()
  busy.value = true; error.value = ''; notice.value = ''
  try { const value = await operation(session.runContext(controller.signal)); if (seq === sequence) apply(value) }
  catch (e) {
    if (seq !== sequence || isAbortError(e)) return
    if (saving.value && editBase.value && e instanceof ApiError && e.status === 409) needsRefresh.value = true
    error.value = e instanceof ApiError && e.status === 409
      ? '版本或请求内容冲突。请刷新详情核对后重试；编辑内容已保留。'
      : e instanceof ApiError && e.status === 403 ? '没有知识运营权限，需要 ingest 权限。反馈仍可单独提交。' : humanizeError(e)
    if (editing.value) reveal(feedbackArea, 'center')
  } finally { if (seq === sequence) busy.value = false }
}
function feedback() {
  const payload = { question: question.value, comment: comment.value, documentId: documentId.value || null, reason: reason.value }
  return run(ctx => api.submitFeedback({ ...payload, idempotencyKey: key('feedback', payload) }, ctx), () => {
    notice.value = '反馈已记录'; comment.value = ''; intents.delete('feedback')
  })
}
function loadFeedback(next = false) {
  const before = next ? feedbacks.value.at(-1)?.id || '~' : '~'
  return run(ctx => api.listFeedback(true, before, ctx), rows => {
    const combined=next ? [...feedbacks.value,...rows] : rows
    feedbacks.value=[...new Map(combined.map(row=>[row.id,row])).values()]
    moreFeedback.value=rows.length===20
    opened.value=true
  })
}
function loadCandidates(direction = 0) {
  const next = direction>0 ? [...cursors.value,candidates.value.at(-1)!.id] : direction<0 ? cursors.value.slice(0,-1) : []
  return run(ctx => api.listCandidates(next.at(-1) || '~', ctx), rows => {
    cursors.value=next
    // 重读列表不能让已经核实的新版本倒退，也不能改写正在编辑的基线。
    candidates.value = rows.map(row => {
      if (row.id !== selected.value?.id) return row
      if (row.version > selected.value.version) updateDetail(row)
      return selected.value
    })
    opened.value=true
  })
}
const assignee=ref('')
function assign(){
 const row=selected.value
 if(!row)return
 return run(ctx=>api.assignCandidate(row,assignee.value.trim(),ctx),v=>{select(v);notice.value='负责人已更新'})
}
function resolved(row:api.Candidate){
 return row.status==='PUBLISHED'&&!!row.probe&&row.probe.total>0&&row.probe.passed===row.probe.total
}
function updateDetail(row: api.Candidate) {
  candidates.value = candidates.value.map(c => c.id === row.id ? row : c)
  selected.value = row
  history.value = []
  summary.value = null
  assignee.value = ''
}
function select(row: api.Candidate) {
  clearDraft()
  updateDetail(row)
  error.value = ''
  notice.value = ''
  reveal(detail, 'start')
}
async function choose(row: api.Candidate) {
  if (busy.value || !(await discard()) || !candidates.value.includes(row)) return
  select(row)
}
function clearDraft() {
  title.value = ''; content.value = ''; category.value = ''; feedbackId.value = null
  checks.value = [{ question: '', requiredText: '' }]
  editing.value = false
  editBase.value = null
  needsRefresh.value = false
  initialDraft.value = ''
  saving.value = false
}
async function cancelEditing() {
  if (busy.value || !(await discard())) return
  clearDraft()
  error.value = ''; notice.value = ''
  reveal(detail)
}
async function newDraft(source?: api.Feedback) {
  if (busy.value || !(await discard())) return
  clearDraft()
  selected.value = null; history.value = []; summary.value = null
  error.value = ''; notice.value = ''
  if (source) {
    feedbackId.value = source.id
    checks.value[0]!.question = source.input.question.slice(0, 500)
  }
  initialDraft.value = JSON.stringify(draft.value)
  editing.value = true
  reveal(editor, 'start')
}
function applyDraft(input: api.KnowledgeDraft) {
  title.value = input.title
  content.value = input.content
  category.value = input.category || ''
  checks.value = input.checks.map(c => ({ ...c }))
}
function edit() {
  if (!selected.value || editing.value || !editable.value || busy.value) return
  // 对象只在完整服务端回执到达后替换，编辑区持有独立副本。
  editBase.value = selected.value
  applyDraft(editBase.value.draft)
  initialDraft.value = JSON.stringify(draft.value)
  feedbackId.value = editBase.value.feedbackId
  editing.value = true
  error.value = ''; notice.value = ''
  reveal(editor, 'start')
}
function merge(input: api.KnowledgeDraft) {
  const row = selected.value
  if (!row || !editable.value || !conflict.value || busy.value || row.id !== editBase.value?.id) return
  editBase.value = row
  applyDraft(row.draft)
  initialDraft.value = JSON.stringify(draft.value)
  applyDraft(input)
  needsRefresh.value = false
  notice.value = '已合并到本地草稿，请核对后保存。'
  reveal(editor, 'start')
}
const editable = computed(() => selected.value && ['DRAFT', 'EVALUATED', 'APPROVED'].includes(selected.value.status))
async function save() {
  if (!canSave.value) return
  const row = editBase.value
  const input = draft.value
  saving.value = true
  try {
    await run(ctx => row ? api.editCandidate(row.id, row.version, input, ctx)
      : api.createCandidate(key('create', { draft: input, feedbackId: feedbackId.value }), feedbackId.value, input, ctx), value => {
      if (!value?.id || !value.draft || !Number.isSafeInteger(value.version) ||
        (row && (value.id !== row.id || value.documentId !== row.documentId || value.version <= row.version)))
        throw new Error('未收到匹配的保存回执。请核对修订记录，编辑内容已保留。')
      select(value)
      notice.value = '草稿已保存，检查和审核通过后才能发布。'
      intents.delete('create')
    })
  } finally { saving.value = false }
}
function act(action: api.CandidateAction) {
  const row = selected.value; if (!row) return
  return run(ctx => api.actOnCandidate(row, action, ctx), value => {
    select(value)
    notice.value = value.status === 'PUBLISHING' ? '入库处理中，请稍后同步状态。' : '已更新，请核对状态和检查结果。'
  })
}
function refresh() {
  const row = selected.value; if (!row) return
  return run(ctx => api.getCandidate(row.id, ctx), value => {
    if (value?.id !== row.id || value.documentId !== row.documentId || !Number.isSafeInteger(value.version) ||
        value.version < row.version || !value.draft) throw new Error('详情未更新，请核对修订编号后重试。')
    updateDetail(value)
    needsRefresh.value = false
    if (editing.value) {
      notice.value = conflict.value ? '' : '当前修订未变化，编辑内容已保留。'
      reveal(feedbackArea, 'center')
    }
  })
}
function rollback() {
  const row = selected.value; if (!row) return
  return run(ctx => api.rollbackCandidate(row.id, key('rollback', row.id), ctx), value => {
    select(value); notice.value = '已创建旧内容草稿，需重新检查、审核和发布；当前线上版本未变。'; intents.delete('rollback')
  })
}
function effect() {
  const row = selected.value; if (!row) return
  return run(ctx => Promise.all([api.candidateHistory(row.id, ctx), api.candidateFeedback(row.id, ctx)]), ([events, counts]) => {
    history.value = events; summary.value = counts
  })
}
const statusNames: Record<api.CandidateStatus, string> = { DRAFT: '草稿', EVALUATED: '内容检查通过', APPROVED: '已审核', PUBLISHING: '发布中', PUBLISH_FAILED: '发布失败', PUBLISHED: '已发布' }
const reasonNames: Record<api.FeedbackReason, string> = { NO_ANSWER: '未找到答案', INCORRECT: '内容不正确', HELPFUL: '有帮助' }
</script>
<template>
  <WorkbenchSection class="rag-governance knowledge-operations" aria-label="知识运营闭环"
    title="知识修订" subtitle="检查草稿、审核发布，再复查检索结果。自动检查通过后仍需人工审核。">
    <template #actions><span class="governance-tag">反馈 · 修订 · 复查</span></template>
    <div v-if="canAccess('ingest')" class="governance-actions">
      <button class="btn btn--primary" :disabled="busy" @click="loadCandidates()">查看修订候选</button>
      <button class="btn btn--ghost" :disabled="busy" @click="loadFeedback()">查看反馈收件箱</button>
      <button class="btn btn--ghost" :disabled="busy" @click="newDraft()">新建知识草稿</button>
    </div>
    <details class="feedback-form" :open="!canAccess('ingest') || !!query">
      <summary>记录检索反馈</summary>
      <form class="ops-feedback" aria-label="检索反馈" @submit.prevent="feedback">
        <div class="governance-section-head">
          <h3>记录检索反馈</h3>
          <button v-if="props.query" type="button" class="btn btn--ghost btn--sm" :disabled="busy" @click="question = props.query || ''">使用当前检索问题</button>
        </div>
        <label>检索问题<input class="form-control" v-model="question" required maxlength="2000" placeholder="输入需要改进的检索问题" /></label>
        <div class="ops-fields">
          <label>反馈类型<select class="form-control" v-model="reason"><option v-for="(name, value) in reasonNames" :key="value" :value="value">{{ name }}</option></select></label>
          <label>关联文档 ID（可选）<input class="form-control" v-model="documentId" maxlength="256" placeholder="填写本次检索关联的文档" /></label>
        </div>
        <label>补充说明<textarea class="form-control" v-model="comment" maxlength="4000" rows="3" placeholder="说明缺失的信息、错误内容或期望结果" /></label>
        <div class="governance-form-footer">
          <span class="governance-muted">反馈将进入收件箱，供后续修订参考。</span>
          <button class="btn btn--primary" :disabled="busy">提交反馈</button>
        </div>
      </form>
      <p v-if="!canAccess('ingest')" class="ops-hint">反馈将由知识维护人员处理，请勿提交密钥或敏感信息。<RouterLink to="/work/access">查看本人权限</RouterLink></p>
    </details>
    <div v-if="!editing" class="governance-feedback" aria-live="polite">
      <InfoNote v-if="busy" tone="neutral" role="status">正在处理…</InfoNote>
      <InfoNote v-if="error" tone="danger" role="alert">{{ error }}</InfoNote>
      <InfoNote v-if="notice && !selected" tone="success" role="status">{{ notice }}</InfoNote>
    </div>
    <div v-if="opened && canAccess('ingest')" class="governance-block">
      <section v-if="feedbacks.length" class="governance-block">
        <h3>反馈收件箱 · 已加载 {{feedbacks.length}} 条</h3>
        <label>筛选评价<select v-model="inboxReason" class="form-control">
          <option value="">全部评价</option>
          <option v-for="(name,value) in reasonNames" :value="value" :key="value">{{name}}</option>
        </select></label>
        <label>搜索已加载问题<input type="search" v-model="inboxSearch" class="form-control"/></label>
        <p>已加载主动反馈中有帮助 {{feedbacks.filter(f=>f.input.reason==='HELPFUL').length}} / {{feedbacks.length}} 条。当前候选页已复查通过 {{candidates.filter(resolved).length}} / {{candidates.length}} 项。</p>
        <p>匹配 {{groups.length}} 个问题，按反馈次数排列。相同问题忽略大小写和连续空格。</p>
        <PagedList :key="JSON.stringify([inboxSearch,inboxReason])" :rows="groups ?? []" label="反馈问题" v-slot="{items:subset}"><ul class="ops-list">
          <li v-for="group in subset" :key="group[0].id">
            <b>{{group[0].input.question}} · {{group.length}} 次</b>
            <PagedList  :rows="group ?? []" label="反馈" v-slot="{items:feedbackPage}"><div v-for="row in feedbackPage" :key="row.id">
              <p>{{reasonNames[row.input.reason]}} {{row.input.documentId || ''}}</p>
              <p>{{row.input.comment}}</p>
              <button class="btn btn--ghost" :disabled="busy" @click="newDraft(row)">基于此反馈修订</button>
            </div></PagedList>
          </li>
        </ul></PagedList>
        <button class="btn btn--ghost" v-if="moreFeedback" :disabled="busy" @click="loadFeedback(true)">下一页反馈</button>
      </section>
      <ul v-if="candidates.length" class="ops-list"><li v-for="row in candidates" :key="row.id"><button class="btn btn--ghost" :disabled="busy" @click="choose(row)">{{ row.draft.title }} · {{ statusNames[row.status] }}</button></li></ul>
      <button class="btn btn--ghost" v-if="cursors.length" :disabled="busy" @click="loadCandidates(-1)">上一页候选</button>
      <button class="btn btn--ghost" v-if="candidates.length === 10" :disabled="busy" @click="loadCandidates(1)">下一页候选</button>
      <p v-if="!feedbacks.length && !candidates.length" class="governance-empty">暂无记录，可提交反馈或新建草稿。</p>
    </div>
    <article v-if="selected" ref="detail" tabindex="-1" class="ops-detail governance-block">
      <h3>{{ selected.draft.title }} · {{ statusNames[selected.status] }}</h3>
      <p class="ops-hint">修订 {{ selected.version }} · 文档 {{ selected.documentId }}</p>
      <p>负责人 · {{selected.assignee||'未分派'}} · {{resolved(selected)?'已复查通过，问题已关闭':'等待验证'}}</p>
      <div v-if="!editing&&!resolved(selected)&&selected.status!=='PUBLISHING'" class="ki-actions">
      <input v-model="assignee" maxlength="128" placeholder="负责人账号，留空认领" aria-label="知识修订负责人"/>
      <button class="btn btn--ghost" :disabled="busy" @click="assign">{{assignee.trim()?'分派修订':'认领修订'}}</button><small>只记录分工，不授予权限</small></div>
      <p v-if="selected.rollbackOf">旧内容来源：{{ selected.rollbackOf }}；重新发布将生成新的文档版本。</p>
      <p v-if="selected.release">文档版本 {{ selected.release.documentVersion || '待分配' }} · 审核人 {{ selected.release.reviewer }} · 入库任务 {{ selected.release.jobId || '尚未确认' }}</p>
      <InfoNote v-if="notice && !editing" tone="success" role="status">{{ notice }}</InfoNote>
      <div v-if="!editing" class="governance-actions">
        <button class="btn btn--ghost" @click="baseline=selected">设为对比基准</button>
        <button v-if="baseline" class="btn btn--ghost" @click="baseline=null">结束对比</button>
      </div>
      <DraftComparison v-if="baseline && !editing" :base="baseline" :latest="selected" />
      <p v-else-if="!editing" class="ops-content" tabindex="0">{{ selected.draft.content }}</p>
      <div class="ops-actions governance-actions">
        <button class="btn btn--ghost" :disabled="busy" @click="refresh">刷新详情</button>
        <button class="btn btn--ghost" v-if="editable && !editing" :disabled="busy" @click="edit">编辑草稿</button>
        <button class="btn btn--ghost" v-if="editable" :disabled="busy || editing" @click="act('evaluate')">检查内容契约</button>
        <button class="btn btn--primary" v-if="selected.status === 'EVALUATED'" :disabled="busy || editing" @click="act('approve')">确认审核通过</button>
        <button class="btn btn--primary" v-if="selected.status === 'APPROVED'" :disabled="busy || editing" @click="act('publish')">发布到知识库</button>
        <button class="btn btn--ghost" v-if="['PUBLISHING', 'PUBLISH_FAILED'].includes(selected.status)" :disabled="busy || editing" @click="act('publish')">恢复发布</button>
        <button class="btn btn--ghost" v-if="selected.release?.publisher" :disabled="busy || editing" @click="act('sync')">同步入库状态</button>
        <button class="btn btn--ghost" v-if="selected.status === 'PUBLISHED'" :disabled="busy || editing" @click="act('probe')">复查检索效果</button>
        <button class="btn btn--ghost" v-if="selected.status === 'PUBLISHED'" :disabled="busy || editing" @click="rollback">用此版本创建回滚草稿</button>
        <button class="btn btn--ghost" :disabled="busy" @click="effect">查看反馈与审计</button>
      </div>
      <div v-for="evidence in [selected.evaluation, selected.probe].filter(Boolean)" :key="evidence!.kind" class="ops-evidence">
        <strong>{{ evidence!.kind === 'CONTENT_CONTRACT' ? '内容契约检查' : '检索复查' }}：{{ evidence!.passed }}/{{ evidence!.total }} 通过</strong>
        <ul><li v-for="(check, index) in evidence!.results" :key="index">{{ check.passed ? '通过' : '未通过' }} · {{ check.question }} · {{ check.reason }}</li></ul>
      </div>
      <p v-if="summary">关联文档主动反馈：未找到答案 {{ summary.NO_ANSWER || 0 }} · 内容不正确 {{ summary.INCORRECT || 0 }} · 有帮助 {{ summary.HELPFUL || 0 }}（不等于完整线上质量指标）</p>
      <PagedList  :rows="history ?? []" label="审核历史" v-slot="{items:subset}"><ol v-if="history.length" class="ops-history"><li v-for="event in subset" :key="event.id">{{ event.action }} · {{ event.actor }} · 修订 {{ event.version }} · {{ beijingTime(event.occurredAt) }}</li></ol></PagedList>
    </article>
    <form v-if="editing" ref="editor" tabindex="-1" class="governance-block" aria-label="知识草稿" @submit.prevent="save">
      <h3>{{ selected ? '编辑草稿' : '新建草稿' }}</h3><p v-if="feedbackId" class="ops-hint">来源反馈：{{ feedbackId }}</p>
      <p v-if="editBase" class="ops-hint">编辑基于修订 {{ editBase.version }} · {{ editBase.documentId }}</p>
      <fieldset :disabled="busy" class="draft-fields">
      <label>标题<input class="form-control" v-model="title" required maxlength="200" /></label>
      <label>类目（可选）<input class="form-control" v-model="category" maxlength="128" /></label>
      <label>正文<textarea class="form-control" v-model="content" required maxlength="50000" rows="8" /></label><DraftSegments :key="selected?.id || feedbackId || 0" v-model="content"/>
      <fieldset><legend>内容与检索检查用例（最多 20 项）</legend>
        <div v-for="(check, index) in checks" :key="index" class="ops-check">
          <label>检查问题<input class="form-control" v-model="check.question" required maxlength="500" /></label>
          <label>必须包含的片段<input class="form-control" v-model="check.requiredText" required maxlength="500" /></label>
          <button class="btn btn--ghost" type="button" :disabled="busy || checks.length === 1" @click="checks.splice(index, 1)">移除此项</button>
        </div>
        <button class="btn btn--ghost" type="button" :disabled="busy || checks.length >= 20" @click="checks.push({ question: '', requiredText: '' })">添加检查项</button>
      </fieldset>
      </fieldset>
      <p class="ops-hint">保存修改后，旧的检查和审核失效。发布中的内容不能直接修改。</p>
      <div ref="feedbackArea" tabindex="-1" class="draft-actions">
        <InfoNote v-if="error" tone="danger" role="alert">{{ error }}</InfoNote>
        <InfoNote v-if="notice" tone="success" role="status">{{ notice }}</InfoNote>
        <InfoNote v-if="conflict" tone="warning" role="alert">
          {{ editable ? '服务器已有更新，比较后合并到本地草稿才能保存。' : '当前状态不允许编辑，草稿已保留，请复制所需内容后退出。' }}
        </InfoNote>
        <div class="ops-actions governance-actions">
          <button class="btn btn--primary" :disabled="!canSave">{{ saving ? '正在保存…' : '保存草稿' }}</button>
          <button v-if="editBase" type="button" class="btn btn--ghost" :disabled="busy" @click="refresh">比较最新版本</button>
          <button class="btn btn--ghost" type="button" :disabled="busy" @click="cancelEditing">取消编辑</button>
        </div>
      </div>
      <DraftComparison v-if="conflict && editBase && selected" :base="editBase" :latest="selected"
        :local="draft" :allow-merge="!!editable && !busy" @merge="merge" />
    </form>
  </WorkbenchSection>
</template>

<style scoped>
.draft-fields, .draft-actions { display: grid; gap: var(--space-4); min-width: 0; }
.feedback-form { margin-top: var(--space-4); }
.feedback-form summary { cursor: pointer; color: var(--primary); }
.feedback-form form { margin-top: var(--space-3); }
</style>
