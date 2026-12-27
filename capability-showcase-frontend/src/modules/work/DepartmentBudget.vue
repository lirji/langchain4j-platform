<script setup lang="ts">
import { useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import { usePageSize } from '../work/preferences'
const listSize = usePageSize()
import { usePagination } from '../_shared/pagination'
import PageNav from '../_shared/PageNav.vue'
import { computed, ref, watch } from 'vue'
import { useSessionStore } from '../../stores/session'
import { useAbortable } from '../../composables/useAbortable'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { root } from './assets'
import { rows, useRead } from './read'
import { useWorkspacePermissions } from './permissions'
import { useNoticeUpdates } from './feed'
const notices = useNoticeUpdates()
const { can } = useWorkspacePermissions()
import {
  checkedBudget, checkedReviews, limitLabel as label, validLimit, validRequest,
  type Budget, type BudgetRequest, type Review,
} from './requestLimits'
const api = root + '/departments'
const session = useSessionStore(),
  request = useAbortable()
const target = ref(''),
  selected = ref(''),
  edit = ref<number | string>(''),
  note = ref(''),
  saving = ref(false)
const budget = useRead(async (ctx) => {
  const name = selected.value
  const data = await governanceJson<Budget>(api + (name ? '?department=' + encodeURIComponent(name) : ''), ctx)
  return checkedBudget(data, name)
})
const pending = useRead(async (ctx) => checkedReviews(await rows<Review>(api + '/pending', ctx)), false)
const verify = ref(false)
const changed = computed(() => selected.value !== target.value.trim())
const canRequest = computed(() => {
  const current = budget.data.value
  return !!current?.department && !!pending.data.value && !alreadyPending.value && !changed.value &&
    !verify.value && !saving.value && validLimit(edit.value) && edit.value !== current.limit
})
const reviewFilter = ref('全部')
const visible = computed(() =>
  (pending.data.value ?? []).filter(
    (r) => reviewFilter.value === '全部' || (r.mine ? '我申请的' : '待我复核') === reviewFilter.value,
  ),
)
const alreadyPending = computed(() =>
  pending.data.value?.some((r) => r.request.department === budget.data.value?.department),
)
const { items: reviews, page, go } = usePagination(() => visible.value, listSize)
watch(reviewFilter, () => go(1))
const adminQuery = ref(false)
watch(budget.data, (value) => {
  if (value) {
    adminQuery.value = value.admin && can('role-admin')
    notices?.department(value, !selected.value)
  }
  if (value?.admin && can('role-admin')) void pending.load()
  else pending.reset()
})
watch(pending.data, value => {
  if (value) notices?.reviews(value)
  if (value && verify.value) {
    verify.value = false
    note.value = '已重读部门预算与待复核申请，请核对最新状态。'
  }
})
function lookup() {
  if (!adminQuery.value || saving.value || budget.busy.value) return
  selected.value = target.value.trim()
  note.value = ''
  edit.value = ''
  void budget.load()
}
async function change(action: 'REQUEST' | 'APPROVE' | 'REJECT' | 'CANCEL', item?: Review) {
  const current = budget.data.value
  if (!can('role-admin') || !current?.admin || saving.value || verify.value) return
  if (item) {
    if (!pending.data.value?.includes(item) || action === 'REQUEST' || item.mine !== (action === 'CANCEL')) return
  } else if (action !== 'REQUEST' || !canRequest.value) return
  const value = edit.value
  const text = { REQUEST: '提交申请', APPROVE: '批准并立即生效', REJECT: '驳回', CANCEL: '撤回' }[action]
  const body = { department: current.department, expected: current.limit, limit: Number(value) }
  const entry = item?.request ?? body
  const expired = () => {
    if (!item || item.request.expires > Date.now()) return false
    verify.value = true
    note.value = '该申请已到期，请刷新部门预算核对最新状态。'
    return true
  }
  if (expired()) return
  if (!(await ask([
    text + '？部门「' + entry.department + '」',
    '日上限 ' + label(entry.expected) + ' → ' + label(entry.limit),
    item ? '申请人 ' + item.request.author + ' · 编号 ' + item.request.id : '另一位管理员批准后生效。',
  ].join('\n'), text))) return
  if (saving.value || verify.value || budget.data.value !== current || !can('role-admin') || expired()) return
  if (item ? !pending.data.value?.includes(item) : !canRequest.value || edit.value !== value) return
  const { signal } = request.fresh()
  saving.value = true
  note.value = ''
  try {
    const result = await governanceJson<BudgetRequest>(
      api + (item ? '/' + encodeURIComponent(item.request.id) + '/' + action : ''),
      session.runContext(signal),
      'POST',
      item ? undefined : body,
    )
    if (signal.aborted) return
    // 申请返回待复核对象；决定接口按契约返回空响应。
    if (!item && (!validRequest(result) || result.department !== body.department ||
        result.expected !== body.expected || result.limit !== body.limit || result.expires <= Date.now())) {
      throw new Error('申请回执与提交内容不一致。')
    }
    note.value =
      entry.department +
      ' · ' +
      {
        REQUEST: '申请已提交，等待另一位管理员复核。',
        APPROVE: '已批准，日上限调整为 ' + label(entry.limit) + '。',
        REJECT: '已驳回，日上限未调整。',
        CANCEL: '已撤回，日上限未调整。',
      }[action]
    // 决定已生效，即使后续查询失败也不再显示这笔复核。其他申请仍以原队列为准。
    if (item && pending.data.value) {
      notices?.reviews(pending.data.value.filter(row => row.request.id !== item.request.id))
      if (action === 'APPROVE' && current.department === entry.department) {
        notices?.department({ ...current, limit: entry.limit }, !selected.value)
      }
    }
    if (!item || entry.department === current.department) edit.value = ''
    await budget.load()
  } catch (e) {
    if (!signal.aborted) {
      verify.value = true
      note.value = humanizeError(e) + ' 请刷新部门预算核对生效上限和待审申请，避免重复操作。'
    }
  } finally {
    saving.value = false
  }
}
</script>
<template>
  <section class="box stack">
    <div class="line">
      <h2>部门日请求预算</h2>
      <button class="link" :disabled="saving || budget.busy.value" @click="budget.load">刷新部门预算</button>
    </div>
    <form v-if="adminQuery" class="row" @submit.prevent="lookup">
      <label>部门 ID
        <input v-model="target" maxlength="256" placeholder="留空查本人部门" :disabled="saving || budget.busy.value" />
      </label>
      <button class="btn btn--ghost" :disabled="saving || budget.busy.value">查询部门</button>
    </form>
    <p v-if="adminQuery && changed" role="status">查询条件已更改，请先查询部门再申请调整。</p>
    <p v-if="budget.error.value" class="problem" role="alert">
      {{ selected || '本人部门' }}的预算读取失败。{{ budget.error.value }}
      <button class="link" :disabled="saving" @click="budget.load">重试原查询</button>
    </p>
    <p v-if="budget.busy.value" role="status">正在读取部门预算…</p>
    <template v-if="budget.data.value">
      <p v-if="budget.data.value.department">
        {{ budget.data.value.department }} · 今日 {{ budget.data.value.used }} /
        {{ label(budget.data.value.limit) }}
      </p>
      <p v-else class="muted">登录身份未提供唯一部门，仍执行租户和个人配额。</p>
      <small>按登录凭证中的完整部门 ID 计数，北京时间零点重置。三项预算任一用尽即停止接收计量请求。</small>
      <template v-if="budget.data.value.admin && can('role-admin')">
        <p v-if="alreadyPending">该部门已有待复核申请，请先处理或等待复核。</p>
        <form v-else-if="budget.data.value.department && pending.data.value" class="row" @submit.prevent="change('REQUEST')">
          <label>新上限（0 为不限）
            <input type="number" min="0" max="100000000" required v-model.number="edit"
              :disabled="saving || changed" :aria-invalid="edit !== '' && !validLimit(edit)" />
          </label>
          <button class="btn btn--primary" :disabled="!canRequest">申请调整 {{ budget.data.value.department }}</button>
          <p v-if="edit !== '' && !validLimit(edit)" class="problem" role="alert">请输入 0 至 100000000 的整数。</p>
        </form>
        <h3>待复核{{ pending.data.value ? ' · ' + pending.data.value.length : '' }}</h3>
        <small>每个部门同时只接受一笔申请，7 天后过期。申请人可以撤回，另一位管理员可批准或驳回。</small>
        <div v-if="pending.error.value" class="problem stack" role="alert">
          <p>无法核对是否已有申请，已暂停新增。{{ pending.error.value }}</p>
          <button class="link" type="button" :disabled="saving" @click="pending.load">重试待复核申请</button>
        </div>
        <p v-else-if="pending.busy.value" role="status">正在读取申请…</p>
        <div v-else-if="pending.data.value" class="row">
          <button
            v-for="f in ['全部', '待我复核', '我申请的']"
            :key="f"
            class="btn"
            :class="reviewFilter === f ? 'btn--primary' : 'btn--ghost'"
            :aria-pressed="reviewFilter === f"
            @click="reviewFilter = f"
          >
            {{ f }}
          </button>
          <span v-if="!visible.length">没有匹配的待复核申请</span>
        </div>
        <div class="line divider" v-for="item in reviews" :key="item.request.id">
          <div>
            <b>{{ item.request.department }} · {{ label(item.request.expected) }} → {{ label(item.request.limit) }}</b>
            <p>{{ item.request.author }} 申请 · {{ knowledgeDate(item.request.expires) }} 到期</p>
          </div>
          <button class="link" v-if="item.mine" :disabled="saving || verify" @click="change('CANCEL', item)">撤回</button>
          <div v-else class="row">
            <button class="btn btn--ghost" :disabled="saving || verify" @click="change('REJECT', item)">驳回</button>
            <button class="btn btn--primary" :disabled="saving || verify" @click="change('APPROVE', item)">批准</button>
          </div>
        </div>
        <PageNav
          :size="listSize"
          label="预算复核"
          :count="visible.length"
          :page="page"
          :disabled="saving"
          @change="go"
        /> </template
    ></template>
    <p v-if="note" :role="verify ? 'alert' : 'status'" :class="{ problem: verify }">{{ note }}</p>
  </section>
</template>
