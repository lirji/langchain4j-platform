<script setup lang="ts">
import { useDeleteConfirmation } from '../../composables/useDeleteConfirmation'
import PagedList from '../_shared/PagedList.vue'
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { ApiError, humanizeError, isAbortError } from '../../api/errors'
import { clearMemory, setExtraction, searchMemory, memoryVersions, memoryAccess, type MemoryVersion, type MemoryHit,
  decideMemory, fetchMemory, fetchMemoryAudit, setMemoryEnabled,
  type MemoryEntry, type MemorySnapshot, type MemoryAudit, type MemoryDecision } from '../../api/memoryGovernance'
import type { RunContext } from '../../types/api'
const props = defineProps<{ standalone?: boolean; focusId?: number }>()
const session = useSessionStore()
const auth = useAuthStore()
const snapshot = ref<MemorySnapshot | null>(null)
const audit = ref<MemoryAudit[]>([])
const busy = ref(false)
const error = ref('')
const note = ref('')
const editing = ref<MemoryEntry | null>(null)
const draft = ref('')
const expiry = ref('')
const pendingDelete = ref<number | null>(null)
const keyword = ref('')
const scopeNames: Record<string,string> = { USER: '个人画像', SESSION: '指定会话', AGENT: 'Agent 私有', TASK: '指定任务', SHARED: '多个 Agent 共享' }
const roles: Record<string,string> = { assistant: '单 Agent', worker: 'DAG 执行', synthesis: 'DAG 汇总' }
const relations: Record<string,string> = { conflict: '可能冲突', duplicate: '可能重复', coexist: '可以并存', similar: '语义相似', related: '相关记忆' }
const scope = ref('USER')
const audience = ref('')
const sharing = ref<number>()
const historyRow = ref<number>()
const versions = ref<MemoryVersion[]>([])
const hits = ref<MemoryHit[] | null>(null)
const comparing = ref<number>()
const merging = ref('')
const category = ref('')
const { confirmDelete, checking, issue } = useDeleteConfirmation()
async function clearAll() {
  const current = snapshot.value
  const target = await confirmDelete('memory.profile.clear')
  if (target && snapshot.value === current) await run(ctx => clearMemory(ctx, target.expectedTenant))
}
const focus = ref(props.focusId)
const counts = computed(() => Array.from(categories, ([code, label]) => ({
  code, label, total: snapshot.value?.items.filter(row => row.type === code).length ?? 0,
})).filter(c => c.total))
const filters = ['全部', '待确认', '已生效', '已固定', '已过期'] as const
type Filter = typeof filters[number]
const filter = ref<Filter>('全部')
const replacing = ref<number | null>(null)
const targetId = ref<number | null>(null)
const categories = new Map(Object.entries({
  personal: '个人信息', work: '工作背景', technology: '技术偏好', communication: '沟通偏好',
  goal: '长期目标', event: '重要事件', project: '项目背景', habit: '行为习惯',
  preference: '偏好', attribute: '个人属性', issue: '长期诉求', other: '其他',
}))
const selected = ref<number[]>([])
const batchLimit = 5

const active = computed(() => snapshot.value?.items.filter(row => row.state === 'ACTIVE' && (!row.visibility || row.visibility === 'USER') && !expired(row)) ?? [])
const target = computed(() => active.value.find(row => row.recordId === targetId.value))
function expired(row: MemoryEntry) {
  return row.expiresAtEpochMs !== null && row.expiresAtEpochMs <= Date.now()
}
function matches(row: MemoryEntry, choice: Filter) {
  switch (choice) {
    case '全部': return true
    case '已过期': return expired(row)
    case '已固定': return row.pinned
    case '待确认': return row.state === 'PENDING'
    case '已生效': return row.state === 'ACTIVE' && !expired(row)
  }
}
function hit(row: MemoryEntry) {
  return hits.value?.find(h => h.recordId === row.recordId && h.version === row.version)
}
const visible = computed(() => {
  const result = (snapshot.value?.items ?? []).filter(row => {
    if (focus.value) return row.recordId === focus.value
    if (category.value && row.type !== category.value) return false
    if (hits.value) return row.recordId === comparing.value || (matches(row, filter.value) && !!hit(row))
    return matches(row, filter.value) && [row.text, row.sourceChatId ?? '', categories.get(row.type ?? '') ?? ''].some(value =>
      value.toLowerCase().includes(keyword.value.trim().toLowerCase()))
  })
  return hits.value ? result.sort((a,b) => (hit(b)?.score ?? 2) - (hit(a)?.score ?? 2)) : result
})
// 只取消检索和比较，输入变化不得中止已发出的审核、修改或清除。
let searching = false
function invalidateSearch() {
  if (searching) {
    sequence++
    controller?.abort()
    searching = false
    busy.value = false
  }
  hits.value = null
  comparing.value = undefined
  focus.value = undefined
  searchMessage.value = ''
}
const searchMessage = ref('')
function clearSearch() {
  invalidateSearch()
  keyword.value = ''
  category.value = ''
  filter.value = '全部'
}
watch([keyword, filter, category], invalidateSearch, { flush: 'sync' })
watch(() => props.focusId, value => {
  clearSearch()
  focus.value = value
})
watch([visible, snapshot], () => { selected.value = [] })
watch(targetId, () => { merging.value = '' })
function share(row: MemoryEntry) {
  scope.value = row.visibility ?? 'USER'; audience.value = row.audience ?? ''; sharing.value = row.recordId
}
async function inspect(row?: MemoryEntry, history = false) {
  if (busy.value) return
  const seq = ++sequence
  searching = !history
  searchMessage.value = ''
  controller?.abort(); controller = new AbortController()
  const ctx = session.runContext(controller.signal)
  busy.value = true; error.value = ''; note.value = ''
  try {
    if (history && row) {
      const data = await memoryVersions(row.recordId, ctx)
      if (seq === sequence) { historyRow.value = row.recordId; versions.value = data }
    } else {
      const data = await searchMemory(row?.text ?? keyword.value.trim(), ctx)
      if (seq !== sequence) return
      if (data.some(h => !snapshot.value?.items.some(r => r.recordId === h.recordId && r.version === h.version))) {
        searchMessage.value = '记忆已有变化，请刷新后重新搜索。'; return
      }
      focus.value = undefined; comparing.value = row?.recordId; hits.value = data
      replacing.value = null
      if (!data.length) searchMessage.value = '没有可比较的个人画像。'
    }
  } catch (e) {
    if (seq !== sequence || isAbortError(e)) return
    if (history) error.value = humanizeError(e)
    else searchMessage.value = '语义检索暂不可用，请稍后重试或使用关键词。'
  } finally {
    if (seq === sequence) { busy.value = false; searching = false }
  }
}
function merge(row: MemoryEntry) {
  const old = target.value
  if (!old || !merging.value.trim()) return
  return run(ctx => decideMemory(row.recordId, { action: 'MERGE', expectedVersion: row.version,
    targetId: old.recordId, targetVersion: old.version, text: merging.value.trim(), type: old.type }, ctx))
}
onMounted(() => { if (props.standalone) void run() })
const pending = computed(() => visible.value.filter(row => row.state === 'PENDING'))
function reviewSelected(action: 'APPROVE' | 'REJECT') {
  const rows = pending.value.filter(row => selected.value.includes(row.recordId))
  if (!rows.length || rows.length > batchLimit) return
  return run(async ctx => {
    // 只处理用户勾选且可见的版本。结果未知时不重发，也不继续提交后续条目。
    const unresolved: number[] = []
    let completed = 0
    for (const [i, row] of rows.entries()) {
      if (ctx.signal?.aborted) return
      try {
        await decideMemory(row.recordId, { expectedVersion: row.version, action }, ctx)
        completed++
      } catch (e) {
        if (ctx.signal?.aborted) return
        if (e instanceof ApiError && [404, 409].includes(e.status)) {
          unresolved.push(row.recordId)
          continue
        }
        unresolved.push(...rows.slice(i).map(item => item.recordId))
        break
      }
    }
    const result = `已${action === 'APPROVE' ? '确认' : '拒绝'} ${completed} 条`
    return unresolved.length ? `${result}，需核对记录 ${unresolved.join('、')}。请查看最新状态。` : result
  })
}
function replaceWith(row: MemoryEntry) {
  const old = target.value
  if (!old || replacing.value !== row.recordId) return
  return run(ctx => decideMemory(row.recordId, { action: 'REPLACE', expectedVersion: row.version,
    targetId: old.recordId, targetVersion: old.version }, ctx))
}
const localTime = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium' })
function editTime(value: number | null) {
  return value === null ? '' : new Date(value + 8 * 3600000).toISOString().slice(0, 19)
}
let sequence = 0
let controller: AbortController | undefined
function reset() {
  clearSearch(); versions.value = []; hits.value = null; historyRow.value = undefined; audience.value = ''
  sharing.value = undefined; merging.value = ''; replacing.value = null; targetId.value = null
  sequence++; controller?.abort(); busy.value = false; snapshot.value = null
  audit.value = []; editing.value = null; draft.value = ''; expiry.value = ''
  error.value = ''; note.value = ''; pendingDelete.value = null
}
watch(() => [session.apiKey, session.edgeBaseUrl, auth.accessToken], reset)
onUnmounted(reset)
async function run(operation?: (ctx: RunContext) => Promise<unknown>) {
  if (busy.value) return
  const seq = ++sequence
  controller?.abort(); controller = new AbortController()
  const ctx = session.runContext(controller.signal)
  busy.value = true; error.value = ''; note.value = ''
  try {
    if (operation) {
      const result = await operation(ctx)
      if (seq !== sequence) return
      note.value = typeof result === 'string' ? result : '已保存'
      editing.value = null; pendingDelete.value = null; replacing.value = null
      audit.value = []; snapshot.value = null
    }
    const data = await fetchMemory(ctx)
    if (seq !== sequence) return
    if (!Array.isArray(data?.items) || typeof data.enabled !== 'boolean' || !Number.isSafeInteger(data.generation)
      || data.items.some(item => !item || typeof item.text !== 'string' || !Number.isSafeInteger(item.recordId))) {
      snapshot.value = null
      error.value = '记忆列表返回格式异常，请重新加载。'
      return
    }
    replacing.value = null; targetId.value = null
    sharing.value = undefined; historyRow.value = undefined; versions.value = []
    hits.value = null; comparing.value = undefined; merging.value = ''; audience.value = ''
    snapshot.value = data
    if (editing.value && !data.items.some(row => row.recordId === editing.value?.recordId && row.version === editing.value?.version)) {
      editing.value = null; draft.value = ''; note.value = '编辑期间记忆已变化，请重新核对。'
    }
  } catch (e) {
    if (seq !== sequence || isAbortError(e)) return
    error.value = e instanceof ApiError && e.status === 409
      ? '记录已有变化或内容重复，请刷新后核对。' : humanizeError(e)
  } finally { if (seq === sequence) busy.value = false }
}
function decide(row: MemoryEntry, action: MemoryDecision['action']) {
  return run(ctx => decideMemory(row.recordId, { expectedVersion: row.version, action }, ctx))
}
function edit(row: MemoryEntry) {
  pendingDelete.value = null; replacing.value = null
  editing.value = row; draft.value = row.text
  expiry.value = editTime(row.expiresAtEpochMs)
}
function save() {
  const row = editing.value
  if (!row || !draft.value.trim() || draft.value.length > 2000) return
  const expiresAtEpochMs = expiry.value === editTime(row.expiresAtEpochMs) ? row.expiresAtEpochMs
    : expiry.value ? Date.parse(`${expiry.value}+08:00`) : null
  if (expiresAtEpochMs !== null && !Number.isFinite(expiresAtEpochMs)) { error.value = '请输入有效时间'; return }
  return run(ctx => decideMemory(row.recordId, { expectedVersion: row.version, action: 'UPDATE',
    text: draft.value.trim(), type: row.type, expiresAtEpochMs }, ctx))
}
async function loadAudit() {
  if (busy.value) return
  const seq = ++sequence
  controller?.abort(); controller = new AbortController(); busy.value = true; error.value = ''
  try {
    const rows = await fetchMemoryAudit(session.runContext(controller.signal))
    if (seq === sequence) audit.value = rows
  } catch (e) { if (seq === sequence && !isAbortError(e)) error.value = humanizeError(e) }
  finally { if (seq === sequence) busy.value = false }
}
const actionNames: Record<string, string> = { MERGE: '合并内容', MERGED: '已并入', EXTRACT_ON: '开启提取', EXTRACT_OFF: '关闭提取',
  ...Object.fromEntries(Object.entries(scopeNames).map(([k,v]) => ['ACCESS_' + k, '范围改为' + v])), REPLACE: '替换生效', SUPERSEDED: '已被替换', PROPOSE: '新增候选', APPROVE: '确认', REJECT: '拒绝', FORGET: '遗忘',
  UPDATE: '修改', PIN: '固定', UNPIN: '取消固定', CLEAR: '清空', ENABLE: '启用', DISABLE: '停用', ADD: '新增', EVICT: '容量回收' }
defineExpose({ refresh: () => run() })
</script>
<template>
  <section class="memory-governance" :class="{ standalone }" aria-label="记忆治理">
    <button type="button" :disabled="busy" @click="run()">{{ snapshot ? '刷新记忆' : '管理记忆' }}</button>
    <p class="hint">抽取结果需确认后才用于后续对话。可修改、固定或遗忘，仅对当前用户生效。</p>
    <p v-if="busy" role="status">正在处理…</p><p v-if="error" role="alert">{{ error }}</p><p v-if="note" role="status">{{ note }}</p>
    <template v-if="snapshot">
      <div v-if="standalone" class="stats">
        <button v-for="choice in filters.slice(0,4)" :key="choice" :aria-pressed="filter === choice" @click="clearSearch(); filter = choice">
          {{ choice }}<strong>{{ snapshot.items.filter(row => matches(row, choice)).length }}</strong>
        </button>
      </div>
      <div v-if="standalone" class="actions">
        <button v-for="c in counts" :key="c.code" :aria-pressed="category === c.code"
          @click="category = category === c.code ? '' : c.code">{{ c.label }} · {{ c.total }}</button>
      </div>
      <div class="actions">
        <span>{{ snapshot.enabled ? '记忆已启用' : '记忆已停用，内容保留且不参与召回' }}</span>
        <button type="button" :disabled="busy" @click="run(ctx => setMemoryEnabled(!snapshot!.enabled, snapshot!.generation, ctx))">{{ snapshot.enabled ? '停用记忆' : '启用记忆' }}</button>
        <button v-if="standalone" :disabled="busy" @click="run(ctx => setExtraction(!snapshot!.autoExtract, snapshot!.generation, ctx))">{{ snapshot.autoExtract ? '关闭自动提取' : '开启自动提取' }}</button>
        <button v-if="standalone && snapshot.items.length" :disabled="busy || checking" @click="clearAll">清空记忆</button>
        <button type="button" :disabled="busy" @click="loadAudit">查看操作记录</button>
      </div>
      <p v-if="issue" role="alert">{{ issue }}</p>
      <p v-if="!snapshot.items.length">暂无记忆。在长期记忆模式对话后，可在此确认新候选。</p>
      <template v-else>
        <h3>{{ standalone ? '我的记忆' : '记忆管理中心' }}</h3>
        <div v-if="standalone" class="hint">语义搜索和冲突比较仅查询已生效的个人画像。点击后会将查询词或候选正文发给嵌入模型。</div>
        <input v-model="keyword" class="form-control" type="search" aria-label="搜索记忆内容或来源会话" placeholder="搜索内容、分类或来源会话" />
        <div class="actions" role="group" aria-label="按状态筛选">
          <button v-if="standalone" :disabled="busy || !keyword.trim()" @click="inspect()">语义搜索</button>
          <button v-if="hits || focus || category || keyword || filter !== '全部'" @click="clearSearch">显示全部记忆</button>
          <button v-for="choice in filters" :key="choice" :aria-pressed="filter === choice"
            @click="filter = choice">{{ choice }} {{ snapshot.items.filter(r => matches(r, choice)).length }}</button>
        </div>
        <p v-if="searchMessage" role="status">{{ searchMessage }}</p>
        <div v-if="pending.length > 1" class="actions batch" role="group" aria-label="批量审核">
          <span>已选 {{ selected.length }} / {{ batchLimit }}</span>
          <button class="approve" :disabled="busy || !selected.length" @click="reviewSelected('APPROVE')">确认所选</button>
          <button :disabled="busy || !selected.length" @click="reviewSelected('REJECT')">拒绝所选</button>
        </div>
        <p v-if="!visible.length">没有匹配的记忆。<button @click="clearSearch">清除筛选</button></p>
      </template>
      <PagedList :key="JSON.stringify([filter,keyword,category,focus,!!hits])" :rows="visible ?? []" label="记忆" v-slot="{items:subset}"><article v-for="row in subset" :key="row.recordId" class="memory-item">
        <div class="item-header">
          <input v-if="row.state === 'PENDING' && pending.length > 1" v-model="selected" type="checkbox"
            :value="row.recordId" :aria-label="`选择记录 ${row.recordId} ${row.text}`"
            :disabled="busy || (selected.length >= batchLimit && !selected.includes(row.recordId))" />
          <span v-if="categories.has(row.type ?? '')" class="category">{{ categories.get(row.type ?? '') }}</span>
          <strong>{{ row.state === 'PENDING' ? '待确认' : expired(row) ? '已过期' : '已生效' }}</strong><span v-if="row.pinned"> · 已固定</span><span v-if="expired(row)"> · 不参与召回</span></div>
        <p v-if="hit(row)" class="category">{{ comparing ? '#' + comparing + ' → ' : '' }}#{{ row.recordId }} · {{ relations[hit(row)!.relation] ?? '关联记忆' }} · 余弦相似度 {{ hit(row)!.score }}</p>
        <p class="memory-text">{{ row.text }}</p>
        <small v-if="standalone">
          {{ scopeNames[row.visibility ?? 'USER'] ?? '未知范围' }} {{ row.audience }} ·
          <template v-if="row.importance != null">重要性 {{ row.importance }} · </template>
          <template v-if="row.useCount != null">入选 {{ row.useCount }} 次 · </template>
        </small>
        <small v-if="row.confidence != null" class="evidence">用户原文 · 模型自评 {{ row.confidence }}%</small>
        <small>记录 {{ row.recordId }} · </small>
        <small>来源会话：{{ row.sourceChatId || '未记录' }} · 版本 {{ row.version }}</small>
        <small v-if="row.expiresAtEpochMs !== null"> · 有效期 {{ localTime.format(row.expiresAtEpochMs) }}（北京时间）</small>
        <div class="actions">
          <template v-if="row.state === 'PENDING'"><button class="approve" :disabled="busy" @click="decide(row, 'APPROVE')">确认记忆</button><button :disabled="busy" @click="decide(row, 'REJECT')">拒绝候选</button></template>
          <button v-if="row.state === 'PENDING' && active.length" :disabled="busy"
            @click="replacing = row.recordId; targetId = null; editing = null; pendingDelete = null">替换旧记忆</button>
          <template v-if="standalone">
            <button v-if="row.state === 'PENDING' && active.length" :disabled="busy" @click="inspect(row)">比较冲突与重复</button>
            <button v-if="hit(row) && comparing" @click="replacing = comparing; targetId = row.recordId">与候选对比</button>
            <button v-if="row.state === 'ACTIVE'" :disabled="busy" @click="share(row)">共享权限</button>
            <button v-if="row.version > 0" :disabled="busy" @click="inspect(row, true)">历史版本</button>
          </template>
          <button :disabled="busy" @click="edit(row)">修改</button>
          <button v-if="row.state === 'ACTIVE'" :disabled="busy" @click="decide(row, row.pinned ? 'UNPIN' : 'PIN')">{{ row.pinned ? '取消固定' : '固定' }}</button>
          <button :disabled="busy" @click="pendingDelete = row.recordId; replacing = null; editing = null">遗忘</button>
        </div>
        <div v-if="historyRow === row.recordId" class="inset">
          <p v-if="!versions.length">暂无正文修订。</p>
          <PagedList  :rows="versions ?? []" label="正文修订" v-slot="{items:versionPage}"><p v-for="v in versionPage" :key="v.version">v{{ v.version }} · {{ localTime.format(v.occurredAtEpochMs) }} · {{ v.text }}
            <button @click="edit(row); draft = v.text">载入编辑</button></p></PagedList>
          <button @click="historyRow = undefined">收起历史</button>
        </div>
        <form v-if="sharing === row.recordId" class="inset" @submit.prevent="run(ctx => memoryAccess(row, scope, audience, ctx))">
          <label>可读取范围<select v-model="scope" class="form-control" @change="audience = ''">
            <option v-for="(label, code) in scopeNames" :key="code" :value="code">{{ label }}</option>
          </select></label>
          <label v-if="scope === 'TASK' || scope === 'SESSION'">{{ scope === 'TASK' ? '中心任务 ID' : '会话 ID' }}
            <input v-model.trim="audience" class="form-control" required pattern="[A-Za-z0-9_\-]+" :maxlength="scope === 'TASK' ? 128 : 96" /></label>
          <select v-if="scope === 'AGENT' || scope === 'SHARED'" v-model="audience" class="form-control" required aria-label="角色">
            <option disabled value="">选择角色</option>
            <template v-if="scope === 'AGENT'"><option v-for="(name, code) in roles" :key="code" :value="code">{{ name }}</option></template>
            <template v-else><option value="worker,synthesis">DAG 执行和汇总</option><option value="assistant,worker">单 Agent 和执行</option><option value="assistant,synthesis">单 Agent 和汇总</option><option value="assistant,worker,synthesis">三个角色</option></template>
          </select>
          <p class="hint">仅本人身份下的指定范围可读。指定范围需服务端启用作用域召回。切换范围即撤销原授权。执行结果可能传给下游节点，已生成的回答不会被撤回。</p>
          <button :disabled="busy">保存权限</button><button type="button" @click="sharing = undefined">取消</button>
        </form>
        <div v-if="replacing === row.recordId" class="confirm">
          <label>选择要替换的旧记忆
            <select v-model="targetId" class="form-control" :disabled="busy">
              <option :value="null" disabled>请选择旧记忆</option>
              <option v-for="old in active" :key="old.recordId" :value="old.recordId">{{ old.text.slice(0, 64) }}</option>
            </select>
          </label>
          <template v-if="target">
            <p class="memory-text">原文 · {{ target.text }}</p>
            <p>确认后移除旧记忆并启用上方候选。旧记忆的固定状态和有效期不会保留。</p>
            <button :disabled="busy" @click="replaceWith(row)">确认替换</button>
            <label>或将两条内容合并到旧记忆，保留其固定和到期设置
              <textarea v-model="merging" rows="2" maxlength="2000" placeholder="输入合并后的完整内容" />
            </label>
            <button :disabled="busy || !merging.trim()" @click="merge(row)">确认合并</button>
          </template>
          <button :disabled="busy" @click="replacing = null">取消</button>
        </div>
        <div v-if="pendingDelete === row.recordId" class="confirm"><p>遗忘将删除这条内容，并阻止先前抽取任务写回。后续新对话仍可能产生新候选。</p><button :disabled="busy" @click="decide(row, 'FORGET')">确认遗忘</button><button :disabled="busy" @click="pendingDelete = null">取消</button></div>
        <form v-if="editing?.recordId === row.recordId" @submit.prevent="save">
          <p v-if="editing.text !== draft" class="memory-text">当前版本 · {{ editing.text }}</p>
          <label>记忆内容<textarea v-model="draft" maxlength="2000" rows="3" required /></label>
          <label>有效期（北京时间，可留空）<input v-model="expiry" step="1" type="datetime-local" /></label>
          <button :disabled="busy || !draft.trim()">{{ row.state === 'PENDING' ? '保存并确认' : '保存修改' }}</button><button type="button" :disabled="busy" @click="editing = null">取消编辑</button>
        </form>
      </article></PagedList>
      <h3 v-if="audit.length">操作时间线 · 最近 50 次</h3>
      <PagedList  :rows="audit ?? []" label="操作记录" v-slot="{items:subset}"><ol v-if="audit.length" aria-label="操作记录"><li v-for="event in subset" :key="event.auditId">{{ localTime.format(event.occurredAtEpochMs) }}（北京时间） · {{ actionNames[event.action] || event.action }} · 记录 {{ event.recordId || '全部' }}</li></ol></PagedList>
    </template>
  </section>
</template>
<style scoped>
.memory-governance { margin-top: var(--space-4); border-top: 1px solid var(--border, #d7dce3); padding-top: var(--space-4); }
.hint, small { color: var(--text-muted, #667085); font-size: var(--fs-sm); }
.memory-item { background: var(--surface); border: 1px solid var(--border, #d7dce3); border-radius: var(--radius); padding: var(--space-3); margin: var(--space-3) 0; }
.memory-text { white-space: pre-wrap; overflow-wrap: anywhere; }
.actions { display: flex; gap: var(--space-2); flex-wrap: wrap; align-items: center; margin-top: var(--unit-10); }
.item-header { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); font-size: var(--fs-sm); }
.item-header input { width: var(--space-4); height: var(--space-4); margin: 0; accent-color: var(--primary); cursor: pointer; }
.category { border-radius: var(--radius-sm); padding: var(--unit-2) var(--space-2); background: var(--primary-soft); color: var(--primary); }
.batch { font-size: var(--fs-sm); padding: var(--space-2) 0; }
.evidence { display: block; margin-bottom: var(--space-1); }
h3 { font-size: var(--fs-base); margin: var(--space-4) 0 var(--space-2); }
button { min-height: var(--control-h-sm); cursor: pointer; border: 1px solid var(--border); border-radius: var(--radius-sm); padding: var(--space-1) var(--unit-10); background: var(--surface); color: var(--text); font-size: var(--fs-sm); }
button:hover, button[aria-pressed=true] { color: var(--primary); border-color: var(--primary); background: var(--primary-soft); }
button.approve { color: var(--primary-fg); background: var(--primary); border-color: var(--primary); }
.confirm button { margin: 0 var(--space-2) var(--space-2) 0; }
.memory-item, .confirm { min-width: 0; overflow-wrap: anywhere; }
select { max-width: 100%; }
 button:disabled { cursor: wait; opacity: .6; }
label { display: block; margin: var(--unit-10) 0; } textarea { display: block; width: 100%; box-sizing: border-box; }
[role='alert'] { color: var(--danger, #b42318); } .confirm { border-left: 3px solid #b42318; padding-left: var(--space-3); }
.stats { display:grid; grid-template-columns:repeat(auto-fit,minmax(var(--stat-min-compact),1fr)); gap:var(--space-3); }
.stats button { text-align:left; padding:var(--space-3); border-radius:var(--radius); }
.stats strong { display:block; font-size:var(--fs-2xl); margin-top:var(--space-1); }
.standalone .memory-item { padding:var(--space-4); border-radius:var(--radius-lg); }
.inset { padding:var(--space-3); background:var(--primary-soft); border-radius:var(--radius); margin-top:var(--space-3); }
.standalone .form-control { max-width:100%; box-sizing:border-box; }
.standalone button { min-height:var(--control-h); }
</style>
