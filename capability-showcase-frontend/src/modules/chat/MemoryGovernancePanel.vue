<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { useSessionStore } from '../../stores/session'
import { useAuthStore } from '../../stores/auth'
import { ApiError, humanizeError, isAbortError } from '../../api/errors'
import { decideMemory, fetchMemory, fetchMemoryAudit, setMemoryEnabled,
  type MemoryEntry, type MemorySnapshot, type MemoryAudit, type MemoryDecision } from '../../api/memoryGovernance'
import type { RunContext } from '../../types/api'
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
watch([keyword, filter, snapshot], () => { selected.value = [] })
const active = computed(() => snapshot.value?.items.filter(row => row.state === 'ACTIVE') ?? [])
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
const visible = computed(() => (snapshot.value?.items ?? []).filter(row =>
  matches(row, filter.value) && [row.text, row.sourceChatId ?? '', categories.get(row.type ?? '') ?? ''].some(value =>
    value.toLowerCase().includes(keyword.value.trim().toLowerCase()))))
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
  keyword.value = ''; filter.value = '全部'; replacing.value = null; targetId.value = null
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
    replacing.value = null; targetId.value = null
    snapshot.value = data
    if (editing.value) editing.value = data.items.find(row => row.recordId === editing.value?.recordId) ?? null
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
const actionNames: Record<string, string> = { REPLACE: '替换生效', SUPERSEDED: '已被替换', PROPOSE: '新增候选', APPROVE: '确认', REJECT: '拒绝', FORGET: '遗忘',
  UPDATE: '修改', PIN: '固定', UNPIN: '取消固定', CLEAR: '清空', ENABLE: '启用', DISABLE: '停用', ADD: '新增', EVICT: '容量回收' }
defineExpose({ refresh: () => run() })
</script>
<template>
  <section class="memory-governance" aria-label="记忆治理">
    <button type="button" :disabled="busy" @click="run()">{{ snapshot ? '刷新记忆' : '管理记忆' }}</button>
    <p class="hint">抽取结果需确认后才用于后续对话。可修改、固定或遗忘，仅对当前用户生效。</p>
    <p v-if="busy" role="status">正在处理…</p><p v-if="error" role="alert">{{ error }}</p><p v-if="note" role="status">{{ note }}</p>
    <template v-if="snapshot">
      <div class="actions">
        <span>{{ snapshot.enabled ? '记忆已启用' : '记忆已停用，内容保留且不参与召回' }}</span>
        <button type="button" :disabled="busy" @click="run(ctx => setMemoryEnabled(!snapshot!.enabled, snapshot!.generation, ctx))">{{ snapshot.enabled ? '停用记忆' : '启用记忆' }}</button>
        <button type="button" :disabled="busy" @click="loadAudit">查看操作记录</button>
      </div>
      <p v-if="!snapshot.items.length">暂无记忆。在长期记忆模式对话后，可在此确认新候选。</p>
      <template v-else>
        <h3>记忆管理中心</h3>
        <input v-model="keyword" class="form-control" type="search" aria-label="搜索记忆内容或来源会话" placeholder="搜索内容、分类或来源会话" />
        <div class="actions" role="group" aria-label="按状态筛选">
          <button v-for="choice in filters" :key="choice" :aria-pressed="filter === choice"
            @click="filter = choice">{{ choice }} {{ snapshot.items.filter(r => matches(r, choice)).length }}</button>
        </div>
        <div v-if="pending.length > 1" class="actions batch" role="group" aria-label="批量审核">
          <span>已选 {{ selected.length }} / {{ batchLimit }}</span>
          <button class="approve" :disabled="busy || !selected.length" @click="reviewSelected('APPROVE')">确认所选</button>
          <button :disabled="busy || !selected.length" @click="reviewSelected('REJECT')">拒绝所选</button>
        </div>
        <p v-if="!visible.length">没有匹配的记忆。<button @click="keyword = ''; filter = '全部'">清除筛选</button></p>
      </template>
      <article v-for="row in visible" :key="row.recordId" class="memory-item">
        <div class="item-header">
          <input v-if="row.state === 'PENDING' && pending.length > 1" v-model="selected" type="checkbox"
            :value="row.recordId" :aria-label="`选择记录 ${row.recordId} ${row.text}`"
            :disabled="busy || (selected.length >= batchLimit && !selected.includes(row.recordId))" />
          <span v-if="categories.has(row.type ?? '')" class="category">{{ categories.get(row.type ?? '') }}</span>
          <strong>{{ row.state === 'PENDING' ? '待确认' : expired(row) ? '已过期' : '已生效' }}</strong><span v-if="row.pinned"> · 已固定</span><span v-if="expired(row)"> · 不参与召回</span></div>
        <p class="memory-text">{{ row.text }}</p>
        <small v-if="row.confidence != null" class="evidence">用户原文 · 模型自评 {{ row.confidence }}%</small>
        <small>记录 {{ row.recordId }} · </small>
        <small>来源会话：{{ row.sourceChatId || '未记录' }} · 版本 {{ row.version }}</small>
        <small v-if="row.expiresAtEpochMs !== null"> · 有效期 {{ localTime.format(row.expiresAtEpochMs) }}（北京时间）</small>
        <div class="actions">
          <template v-if="row.state === 'PENDING'"><button class="approve" :disabled="busy" @click="decide(row, 'APPROVE')">确认记忆</button><button :disabled="busy" @click="decide(row, 'REJECT')">拒绝候选</button></template>
          <button v-if="row.state === 'PENDING' && active.length" :disabled="busy"
            @click="replacing = row.recordId; targetId = null; editing = null; pendingDelete = null">替换旧记忆</button>
          <button :disabled="busy" @click="edit(row)">修改</button>
          <button v-if="row.state === 'ACTIVE'" :disabled="busy" @click="decide(row, row.pinned ? 'UNPIN' : 'PIN')">{{ row.pinned ? '取消固定' : '固定' }}</button>
          <button :disabled="busy" @click="pendingDelete = row.recordId; replacing = null; editing = null">遗忘</button>
        </div>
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
      </article>
      <ol v-if="audit.length" aria-label="操作记录"><li v-for="event in audit" :key="event.auditId">{{ localTime.format(event.occurredAtEpochMs) }}（北京时间） · {{ actionNames[event.action] || event.action }} · 记录 {{ event.recordId || '全部' }}</li></ol>
    </template>
  </section>
</template>
<style scoped>
.memory-governance { margin-top: 1rem; border-top: 1px solid var(--border, #d7dce3); padding-top: 1rem; }
.hint, small { color: var(--text-muted, #667085); font-size: .85rem; }
.memory-item { background: var(--surface); border: 1px solid var(--border, #d7dce3); border-radius: 8px; padding: .8rem; margin: .7rem 0; }
.memory-text { white-space: pre-wrap; overflow-wrap: anywhere; }
.actions { display: flex; gap: .5rem; flex-wrap: wrap; align-items: center; margin-top: .6rem; }
.item-header { display: flex; flex-wrap: wrap; align-items: center; gap: .45rem; font-size: var(--fs-sm); }
.item-header input { width: 17px; height: 17px; margin: 0; accent-color: var(--primary); cursor: pointer; }
.category { border-radius: var(--radius-sm); padding: 2px 7px; background: var(--primary-soft); color: var(--primary); }
.batch { font-size: var(--fs-sm); padding: .5rem 0; }
.evidence { display: block; margin-bottom: .25rem; }
h3 { font-size: var(--fs-base); margin: 1rem 0 .5rem; }
button { min-height: 32px; cursor: pointer; border: 1px solid var(--border); border-radius: var(--radius-sm); padding: 4px 9px; background: var(--surface); color: var(--text); font-size: var(--fs-sm); }
button:hover, button[aria-pressed=true] { color: var(--primary); border-color: var(--primary); background: var(--primary-soft); }
button.approve { color: var(--primary-fg); background: var(--primary); border-color: var(--primary); }
.confirm button { margin: 0 .5rem .5rem 0; }
.memory-item, .confirm { min-width: 0; overflow-wrap: anywhere; }
select { max-width: 100%; }
 button:disabled { cursor: wait; opacity: .6; }
label { display: block; margin: .6rem 0; } textarea { display: block; width: 100%; box-sizing: border-box; }
[role='alert'] { color: var(--danger, #b42318); } .confirm { border-left: 3px solid #b42318; padding-left: .7rem; }
</style>
