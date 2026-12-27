<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { usePageSize } from '../work/preferences'
const listSize = usePageSize()
import { watch, computed, ref, nextTick, inject, onMounted } from 'vue'
import { usePagination } from '../_shared/pagination'
import PageNav from '../_shared/PageNav.vue'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { useDesk } from './desk'
import { useFeed } from './feed'
const { busy, error, data, load, readKnown, isRead, attention, action, mark, saving, msg } = useFeed()
const filters = ['全部', '需关注', '审批', '任务', '模型与配额', '已办结']
import { routeLocationKey } from 'vue-router'
const route = inject(routeLocationKey, null)
const entry = computed(() => route?.query.view === 'attention' ? '需关注' : '全部')
// 筛选词和定位信息只在当前身份的工作台内存中保留，不写入链接。
const memo = useDesk('notification-return', () => ({
  entry: '', category: '', keyword: '', unread: false, page: 1, id: '',
}))
const returning = !!memo.id && memo.entry === entry.value
const category = ref(returning ? memo.category : entry.value)
const onlyUnread = ref(returning && memo.unread)
const keyword = ref(returning ? memo.keyword : '')
const filterUnread = computed(() => onlyUnread.value && readKnown.value)
watch(entry, value => {
  category.value = value
  keyword.value = ''
  onlyUnread.value = false
})
function priority(id: string) {
  return !attention(id)
    ? 0
    : id.startsWith('task:') || id.startsWith('model:') || id.endsWith(':true')
      ? 2
      : 1
}
function topic(id: string) {
  return /^(review|approve|flow):/.test(id) ? '审批' : id.startsWith('task:') ? '任务' : '模型与配额'
}
function matches(id: string, filter: string) {
  if (filter === '全部') return true
  if (filter === '已办结') return !attention(id)
  if (filter === '需关注') return attention(id)
  return filter === topic(id)
}
const searched = computed(() => {
  const term = keyword.value.trim().toLowerCase()
  return (data.value?.items || []).filter((n) => (n.title + ' ' + n.summary).toLowerCase().includes(term))
})
const counts = computed(() =>
  filters.map(
    (filter) =>
      searched.value.filter(({ id }) => matches(id, filter) && (!filterUnread.value || !isRead(id))).length,
  ),
)
const selected = computed(() =>
  searched.value
    .filter(({ id }) => matches(id, category.value))
    .sort((a, b) => priority(b.id) - priority(a.id)),
)
const unread = computed(() => selected.value.filter((n) => !isRead(n.id)))
const visible = computed(() => (filterUnread.value ? unread.value : selected.value))
const { items: pageItems, page, go } = usePagination(() => visible.value, listSize)
function clearFilters() {
  category.value = '全部'
  keyword.value = ''
  onlyUnread.value = false
}
const pageUnread = computed(() => pageItems.value.filter((n) => !isRead(n.id)))
// 分页组件会把临时空列表夹到第一页。只有可靠结果或用户主动操作才能改写恢复位置。
const resumePage = ref(returning ? memo.page : 1)
let returnId = returning ? memo.id : ''
const refreshButton = ref<HTMLButtonElement>()
function changePage(n: number) {
  returnId = ''
  go(n)
  resumePage.value = page.value
}
watch([onlyUnread, category, keyword, entry], () => changePage(1))
const list = ref<HTMLElement>()
const search = ref<HTMLInputElement>()
function remember(id: string, event: MouseEvent) {
  if (event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) return
  Object.assign(memo, {
    entry: entry.value, category: category.value, keyword: keyword.value,
    unread: onlyUnread.value, page: page.value, id,
  })
}
async function restorePosition() {
  const snapshot = data.value
  if (!snapshot || snapshot.unavailable) return
  const id = returnId
  const index = id ? visible.value.findIndex(item => item.id === id) : -1
  go(index < 0 ? resumePage.value : Math.floor(index / listSize.value) + 1)
  // 部分来源缺失或未读筛选暂时失效时，先允许浏览，稍后再核对真实页数。
  if ((onlyUnread.value && !readKnown.value) || (snapshot.issues.length && index < 0)) return
  resumePage.value = page.value
  if (!id) return
  returnId = ''
  await nextTick()
  if (snapshot !== data.value || (document.activeElement !== document.body &&
      document.activeElement !== refreshButton.value)) return
  const link = Array.from(list.value?.querySelectorAll<HTMLElement>('[data-notice]') ?? [])
    .find(el => el.dataset.notice === id)
  ;(link ?? search.value)?.focus()
}
onMounted(() => {
  memo.id = ''
  void restorePosition()
})
watch(data, async (current, previous) => {
  // DOM 更新前记录仍在操作的通知，跨页重排后只恢复原对象，用户已移走焦点则不抢回。
  const active = document.activeElement
  const item = list.value?.contains(active) && active?.closest('article')
  const id = item && item.querySelector<HTMLElement>('[data-notice]')?.dataset.notice
  if (!current || !previous || current.items === previous.items || !id || returnId) return restorePosition()
  const index = visible.value.findIndex(row => row.id === id)
  if (index >= 0) changePage(Math.floor(index / listSize.value) + 1)
  else await restorePosition()
  await nextTick()
  if (data.value !== current || !list.value || (document.activeElement !== document.body && document.activeElement !== active)) return
  const link = Array.from(list.value.querySelectorAll<HTMLElement>('[data-notice]')).find(el => el.dataset.notice === id)
  const button = link?.closest('article')?.querySelector('button')
  const target = (active?.tagName === 'BUTTON' && button) || link || search.value
  if (target && document.activeElement !== target) target.focus()
})
async function refresh() {
  await load()
  await nextTick()
  if (document.activeElement === document.body) refreshButton.value?.focus({ preventScroll: true })
}
async function markOne(id: string, index: number, event: Event) {
  const trigger = event.currentTarget
  await mark([id])
  await nextTick()
  if (
    !isRead(id) ||
    !list.value ||
    (document.activeElement !== document.body && document.activeElement !== trigger)
  )
    return
  const links = list.value.querySelectorAll('article a')
  const target = links[Math.min(index, links.length - 1)] as HTMLElement | undefined
  ;(target ?? search.value)?.focus()
}
</script>
<template>
  <div class="work">
    <PageHeading icon="bell" title="通知中心" hint="页面可见时每分钟更新一次。">
      <button ref="refreshButton" class="btn btn--ghost" :disabled="busy || saving" @click="refresh">刷新</button>
    </PageHeading>
    <section class="box stack feed">
      <p v-if="data?.unavailable" class="problem" role="alert">
        通知来源暂不可用，请刷新重试。
      </p>
      <small v-if="data?.unavailable && resumePage > 1" class="muted">
        已保留筛选和第 {{ resumePage }} 页的位置，刷新成功后将重新定位。
      </small>
      <details v-if="data?.issues.length">
        <summary>
          <template v-if="data.unavailable">查看失败原因（{{ data.issues.length }}）</template>
          <template v-else>{{ data.issues.length }} 个来源不可用，仅统计已加载项</template>
        </summary>
        <p v-for="issue in data.issues" :key="issue" class="problem">{{ issue }}</p>
      </details>
      <nav class="work-tabs" aria-label="通知分类">
        <button v-for="(f, i) in filters" :key="f" :aria-pressed="category === f" @click="category = f">
          {{ f }} <span v-if="data && !data.unavailable" aria-hidden="true" class="count">{{ counts[i] }}</span>
        </button>
      </nav>
      <div class="controls">
        <input
          ref="search"
          v-model="keyword"
          type="search"
          placeholder="搜索标题或摘要"
          aria-label="搜索通知"
        />
        <label>
          <input type="checkbox" :checked="filterUnread" :disabled="!readKnown"
            @change="onlyUnread = ($event.target as HTMLInputElement).checked" />
          只看未读<template v-if="readKnown">（{{ unread.length }}）</template>
        </label>
        <button
          class="link batch"
          :disabled="busy || !readKnown || saving || !pageUnread.length"
          @click="mark(pageUnread.map((v) => v.id))"
        >
          {{
            keyword || category === '全部' || visible.length > listSize ? '本页全部已读' : '本类全部已读'
          }}
        </button>
      </div>
      <div class="line">
        <small role="status" v-if="data && !data.unavailable">
          <template v-if="busy">正在更新，暂时显示上次结果 · </template>
          匹配 {{ visible.length }} 条
          <template v-if="readKnown"> · 本页未读 {{ pageUnread.length }} 条 · 标为已读后，待办仍需处理</template>
        </small>
        <button v-if="keyword || onlyUnread || category !== '全部'" class="link" @click="clearFilters">
          清除筛选
        </button>
      </div>
      <details>
        <summary>哪些通知需要关注？</summary>
        <p>
          待审批、预算复核、失败任务、模型告警和用量达到 80% 的配额提醒优先展示。标为已读不会处理对应事项。
        </p>
        <small>汇总最近 100 项已结束任务、50 项待办及最近 30 笔申请的结果。已读标记保存 30 天。</small>
      </details>
      <p class="problem" role="alert" v-if="error || msg">{{ error || msg }}</p>
      <p v-if="data && !data.unavailable && !readKnown && !msg" class="problem" role="alert">
        已读状态暂不可用。仍可查看通知，刷新后再筛选未读或标为已读。
      </p>
      <p v-if="data?.modelCoverage && data.modelCoverage.total > 0" class="muted">
        模型告警已收录 {{ data.modelCoverage.shown }} / {{ data.modelCoverage.total }} 项，按近 24 小时失败次数降序。
        <RouterLink to="/work/readiness#models">查看全部模型告警 →</RouterLink>
      </p>
      <p v-if="busy && !data" role="status">正在读取通知…</p>
      <p v-else-if="!busy && data && !data.unavailable && !visible.length" class="empty">
        {{
          data.issues.length
            ? '已加载的来源中没有符合条件的通知。可刷新重试。'
            : keyword
              ? '没有匹配的通知，请更换关键词。'
              : filterUnread
                ? '当前范围没有未读通知。'
                : '当前分类暂无通知。'
        }}
      </p>
      <div ref="list" class="entries" :aria-busy="busy">
        <article v-for="(n, index) in pageItems" :key="n.id" :class="{ fresh: readKnown && !isRead(n.id) }">
          <div class="notice">
            <div class="meta">
              <small>{{ topic(n.id) }} · {{ !readKnown ? '已读状态未知' : isRead(n.id) ? '已读' : '未读' }}</small>
              <span v-if="attention(n.id)" class="priority" :class="{ urgent: priority(n.id) === 2 }">{{
                priority(n.id) === 2 ? '优先处理' : '需关注'
              }}</span>
              <small v-else>已办结</small>
              <time v-if="n.at">{{ knowledgeDate(n.at) }} 北京时间</time>
            </div>
            <h2>{{ n.title }}</h2>
            <p class="muted">{{ n.summary }}</p>
          </div>
          <div class="actions-row">
            <RouterLink :to="n.link" :data-notice="n.id" @click="remember(n.id, $event)">{{ action(n.id) }} →</RouterLink>
            <button
              v-if="readKnown && !isRead(n.id)"
              class="link"
              :aria-label="'标为已读 · ' + n.title + ' · ' + n.summary"
              :disabled="saving"
              :aria-disabled="busy"
              @click="!busy && markOne(n.id, index, $event)"
            >
              标为已读
            </button>
          </div>
        </article>
      </div>
      <PageNav :size="listSize" label="通知" :page="page" :count="visible.length" @change="changePage" />
    </section>
  </div>
</template>

<style scoped>
.feed .work-tabs {
  margin: 0;
  gap: var(--space-1) var(--space-4);
}
.count {
  font-size: var(--fs-xs);
  font-variant-numeric: tabular-nums;
}
.controls,
.actions-row,
.meta,
article {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-3);
}
.controls input[type='search'] {
  flex: 1 1 var(--card-min);
  max-width: 100%;
  min-width: 0;
}
.controls label {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  cursor: pointer;
}
.batch {
  margin-inline-start: auto;
}
.controls label:has(input:disabled),
.controls .batch:disabled {
  cursor: not-allowed;
  color: var(--text-muted);
}
details,
time {
  font-size: var(--fs-sm);
  color: var(--text-muted);
}
summary {
  cursor: pointer;
}
article {
  border-top: 1px solid var(--border);
  padding: var(--space-4) var(--space-2);
}
article:focus-within,
article:hover {
  background: var(--surface-2);
}
.notice {
  min-width: 0;
  flex: 1 1 var(--card-min);
  overflow-wrap: anywhere;
}
.meta {
  gap: var(--space-1) var(--space-2);
}
.meta small:first-child {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}
.meta small:first-child::before {
  content: '';
  width: var(--space-2);
  height: var(--space-2);
  border-radius: var(--radius-pill);
  background: var(--border-strong);
}
.fresh .meta small:first-child::before {
  background: var(--primary);
}
.notice h2 {
  font-size: var(--fs-md);
  margin-block: var(--space-1);
  font-weight: 500;
}
.fresh h2 {
  font-weight: 650;
}
.priority {
  font-size: var(--fs-xs);
  color: var(--primary);
  background: var(--primary-soft);
  padding: var(--unit-2) var(--space-2);
  border-radius: var(--radius-sm);
}
.urgent {
  color: var(--danger);
  background: var(--danger-soft);
}
.actions-row {
  gap: var(--space-4);
}
.actions-row .link {
  color: var(--text-muted);
}
.actions-row > * {
  display: inline-flex;
  align-items: center;
  min-height: var(--unit-36);
}
@media (max-width: 640px) {
  .controls input[type='search'] {
    flex-basis: 100%;
    width: 100%;
  }
  .actions-row {
    width: 100%;
    justify-content: space-between;
  }
  .actions-row > * {
    min-height: var(--nav-touch-min);
  }
  article {
    gap: var(--space-1);
    padding: var(--space-3) 0;
  }
  .feed .work-tabs {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: var(--space-1);
  }
  .feed .work-tabs button {
    font-size: var(--fs-sm);
    padding-inline: 0;
  }
}
</style>
