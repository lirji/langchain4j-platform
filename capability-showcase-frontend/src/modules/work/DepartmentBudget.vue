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
const { can } = useWorkspacePermissions()
interface Budget {
  department: string
  used: number
  limit: number
  admin: boolean
}
interface Review {
  mine: boolean
  request: {
    department: string
    author: string
    id: string
    expected: number
    limit: number
    expires: number
  }
}
const api = root + '/departments'
const session = useSessionStore(),
  request = useAbortable()
const target = ref(''),
  selected = ref(''),
  edit = ref<number | string>(''),
  note = ref(''),
  saving = ref(false)
const budget = useRead((ctx) =>
  governanceJson<Budget>(
    api + (selected.value ? '?department=' + encodeURIComponent(selected.value) : ''),
    ctx,
  ),
)
const pending = useRead((ctx) => rows<Review>(api + '/pending', ctx), false)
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
  if (value) adminQuery.value = value.admin && can('role-admin')
  if (value?.admin && can('role-admin')) void pending.load()
})
function lookup() {
  if (!adminQuery.value || saving.value || budget.busy.value) return
  selected.value = target.value.trim()
  note.value = ''
  edit.value = ''
  void budget.load()
}
const label = (n: number) => (n === 0 ? '不限' : String(n))
async function change(action: 'REQUEST' | 'APPROVE' | 'REJECT' | 'CANCEL', item?: Review['request']) {
  const current = budget.data.value
  if (!can('role-admin') || !current?.admin || saving.value) return
  const value = edit.value
  if (
    !item &&
    (selected.value !== target.value.trim() ||
      !current.department ||
      typeof value !== 'number' ||
      !Number.isInteger(value) ||
      value < 0 ||
      value > 100000000 ||
      value === current.limit)
  )
    return
  const text = { REQUEST: '提交申请', APPROVE: '批准并立即生效', REJECT: '驳回', CANCEL: '撤回' }[action]
  const body = { department: current.department, expected: current.limit, limit: Number(value) }
  const entry = item ?? body
  if (
    !(await ask(
      text + '？部门 ' + entry.department + ' 的日上限 ' + label(entry.expected) + ' → ' + label(entry.limit),
    ))
  )
    return
  if (saving.value || budget.data.value !== current || (!item && (selected.value !== target.value.trim() || edit.value !== value))) return
  const { signal } = request.fresh()
  saving.value = true
  note.value = ''
  try {
    await governanceJson(
      api + (item ? '/' + item.id + '/' + action : ''),
      session.runContext(signal),
      'POST',
      item ? undefined : body,
    )
    if (signal.aborted) return
    note.value =
      entry.department +
      ' · ' +
      {
        REQUEST: '申请已提交，等待另一位管理员复核。',
        APPROVE: '已批准，日上限调整为 ' + label(entry.limit) + '。',
        REJECT: '已驳回，日上限未调整。',
        CANCEL: '已撤回，日上限未调整。',
      }[action]
    edit.value = ''
    await budget.load()
  } catch (e) {
    if (!signal.aborted) note.value = humanizeError(e) + ' 请刷新核对生效上限和待审申请。'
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
    <p v-if="adminQuery && selected !== target.trim()" role="status">查询条件已更改，请先查询部门再申请调整。</p>
    <p v-if="budget.error.value" class="problem" role="alert">
      {{ selected || '本人部门' }}的预算读取失败。{{ budget.error.value }}
      <button class="link" :disabled="saving" @click="budget.load">重试原查询</button>
    </p>
    <template v-if="budget.data.value">
      <p v-if="budget.data.value.department">
        {{ budget.data.value.department }} · 今日 {{ budget.data.value.used }} /
        {{ label(budget.data.value.limit) }}
      </p>
      <p v-else class="muted">登录身份未提供唯一部门，仍执行租户和个人配额。</p>
      <small>按登录凭证中的完整部门 ID 计数，北京时间零点重置。三项预算任一用尽即停止接收计量请求。</small>
      <template v-if="budget.data.value.admin && can('role-admin')">
        <p v-if="alreadyPending">该部门已有待复核申请，请先处理或等待复核。</p>
        <form v-else-if="budget.data.value.department" class="row" @submit.prevent="change('REQUEST')">
          <label
            >新上限（0 为不限）<input type="number" min="0" max="100000000" required v-model.number="edit" :disabled="saving || selected !== target.trim()"
          /></label>
          <button
            class="btn btn--primary"
            :disabled="
              saving || edit === '' || edit === budget.data.value.limit || selected !== target.trim()
            "
          >
            申请调整 {{ budget.data.value.department }}
          </button>
        </form>
        <h3>待复核 · {{ pending.data.value?.length ?? '…' }}</h3>
        <small>每个部门同时只接受一笔申请，7 天后过期。申请人可以撤回，另一位管理员可批准或驳回。</small>
        <p v-if="pending.error.value" class="problem">{{ pending.error.value }}</p>
        <p v-else-if="pending.busy.value">正在读取申请…</p>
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
        <div class="line divider" v-for="{ request: r, mine } in reviews" :key="r.id">
          <div>
            <b>{{ r.department }} · {{ label(r.expected) }} → {{ label(r.limit) }}</b>
            <p>{{ r.author }} 申请 · {{ knowledgeDate(r.expires) }} 到期</p>
          </div>
          <button class="link" v-if="mine" :disabled="saving" @click="change('CANCEL', r)">撤回</button>
          <div v-else class="row">
            <button class="btn btn--ghost" :disabled="saving" @click="change('REJECT', r)">驳回</button
            ><button class="btn btn--primary" :disabled="saving" @click="change('APPROVE', r)">批准</button>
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
    <p role="status">{{ note }}</p>
  </section>
</template>
