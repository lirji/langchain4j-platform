<script setup lang="ts">
import { takeActionKey } from '../../utils/keyboard'
/**
 * 通用「行集 → 表格」展示组件（领域工作台复用）。
 * 输入为一组行对象；列由行键并集推导（或显式传入）。纯展示，横向可滚动、AA 语义化表格。
 * 值为对象/数组时以紧凑 JSON 呈现；null/undefined 显示为「—」。不臆造任何字段。
 */
import { usePageSize } from '../work/preferences'
const listSize = usePageSize()
import { computed, nextTick, ref, watch } from 'vue'
import PageNav from './PageNav.vue'
import { usePagination } from './pagination'

const props = defineProps<{
  rows: Record<string, unknown>[]
  columns?: string[]
  caption?: string
  serverPage?: boolean
}>()

import SizeSelect from '../work/SizeSelect.vue'
import Drawer from '../work/Drawer.vue'
const field = ref('')
const hidden = ref<string[]>([])
const currentIndex = ref(-1)
const tableBody = ref<HTMLElement>()
const selected = ref(new Set<Record<string, unknown>>())
const allCols = computed<string[]>(() => {
  if (props.columns?.length) return props.columns
  const seen: string[] = []
  for (const row of props.rows) {
    for (const k of Object.keys(row)) if (!seen.includes(k)) seen.push(k)
  }
  return seen
})

const cols = computed(() => allCols.value.filter((c, i) => !i || !hidden.value.includes(c)))
const someChecked = computed(() => items.value.some((row) => selected.value.has(row)))
const allChecked = computed(() => items.value.length > 0 && items.value.every((r) => selected.value.has(r)))
function selectPage() {
  const on = !allChecked.value
  for (const r of items.value)
    if (on) selected.value.add(r)
    else selected.value.delete(r)
}
function fmt(v: unknown): string {
  if (v === null || v === undefined) return '—'
  if (typeof v === 'object') {
    try {
      return JSON.stringify(v)
    } catch {
      return String(v)
    }
  }
  return String(v)
}
const query = ref(''),
  sort = ref(''),
  direction = ref(1)
function order(c: string) {
  if (sort.value !== c) {
    sort.value = c
    direction.value = 1
  } else if (direction.value === 1) {
    direction.value = -1
  } else {
    sort.value = ''
  }
}
const results = computed(() => {
  const term = query.value.trim().toLowerCase()
  const rows = props.rows.filter((row) =>
    cols.value.some((c) => (!field.value || field.value === c) && fmt(row[c]).toLowerCase().includes(term)),
  )
  const k = sort.value
  return !k
    ? rows
    : rows.sort((a, b) => {
        const left = a[k],
          right = b[k]
        if (typeof left === 'number' && typeof right === 'number') return direction.value * (left - right)
        return direction.value * fmt(left).localeCompare(fmt(right), 'zh-CN', { numeric: true })
      })
})
const { items, page, go } = usePagination(
  () => results.value,
  computed(() => (props.serverPage ? Math.max(1, props.rows.length) : listSize.value)),
)
// 只收起确实缺失的字段。保留首列、排序依据与有业务含义的占位文字。
const showEmpty = ref(false)
function optionalBlank(row: Record<string, unknown>, key: string) {
  if (cols.value.length <= 6 || query.value.trim() || key === cols.value[0] || key === sort.value)
    return false
  return row[key] == null || row[key] === ''
}
const hasBlanks = computed(() => items.value.some((row) => cols.value.some((key) => optionalBlank(row, key))))
watch([query, sort, direction, field, listSize], () => {
  currentIndex.value = -1
  go(1)
})
watch([query, field, hidden, () => props.rows], () => {
  selected.value.clear()
  currentIndex.value = -1
})
watch(cols, () => {
  if (!cols.value.includes(field.value)) field.value = ''
  if (!cols.value.includes(sort.value)) sort.value = ''
})
import { useDesk } from '../work/desk'
import { reactive } from 'vue'
const widths = ref<Record<string, number>>({})
const frozen = ref(false),
  name = ref('')
const snapshot = () => ({
  query: query.value,
  field: field.value,
  sort: sort.value,
  direction: direction.value,
  hidden: [...hidden.value],
  widths: { ...widths.value },
  frozen: frozen.value,
  size: listSize.value,
})
type View = ReturnType<typeof snapshot>
const store = useDesk('views', () => reactive(new Map<string, Map<string, View>>()))
const views = computed(() => {
  const key = JSON.stringify([location.pathname, props.caption, allCols.value])
  if (!store.has(key)) store.set(key, new Map())
  return store.get(key)!
})
const viewNotice = ref('')
function saveView() {
  if (!name.value) return
  viewNotice.value = (views.value.has(name.value) ? '已更新' : '已保存') + '「' + name.value + '」'
  views.value.set(name.value, snapshot())
  name.value = ''
}
function removeView(key: string) {
  views.value.delete(key)
  if (name.value === key) name.value = ''
  viewNotice.value = '已移除「' + key + '」'
}
function apply(key: string, v: View) {
  name.value = key
  viewNotice.value = '已应用「' + key + '」'
  query.value = v.query
  field.value = v.field
  sort.value = v.sort
  direction.value = v.direction
  hidden.value = [...v.hidden]
  widths.value = { ...v.widths }
  frozen.value = v.frozen
  listSize.value = v.size
  go(1)
}
function resize(e: PointerEvent, c: string) {
  const el = e.currentTarget as HTMLElement,
    origin = el.parentElement!.offsetWidth
  el.setPointerCapture(e.pointerId)
  el.onpointermove = (ev) => {
    widths.value[c] = Math.min(720, Math.max(88, origin + ev.clientX - e.clientX))
  }
  el.onlostpointercapture = () => {
    el.onpointermove = null
  }
}
function style(c: string) {
  const w = widths.value[c]
  return w ? { width: w + 'px', minWidth: w + 'px', maxWidth: w + 'px' } : undefined
}
const detailBody = ref<HTMLElement>()
// 用筛选、排序后的序号定位。表格可接收普通对象或响应式行，不能依赖引用相等。
const detail = computed(() => results.value[currentIndex.value])
const rowNumber = (index: number) => (page.value - 1) * listSize.value + index + 1
async function moveDetail(delta: number) {
  const index = currentIndex.value + delta
  const row = results.value[index]
  if (!row) return
  if (!props.serverPage) go(Math.floor(index / listSize.value) + 1)
  showDetail(index)
  await nextTick()
  const body = detailBody.value
  if (!body || currentIndex.value !== index) return
  body.closest('dialog')?.scrollTo?.({ top: 0 })
  // 首尾处原按钮会被禁用，焦点留在当前抽屉的可用翻条按钮上。
  if (index === 0 || index === results.value.length - 1)
    body.querySelector<HTMLButtonElement>('.rt__pager button:enabled')?.focus({ preventScroll: true })
}
function chooseSort(event: Event) {
  sort.value = (event.target as HTMLSelectElement).value
  direction.value = 1
}
function dismissDetail() {
  currentIndex.value = -1
}
async function closeDetail() {
  const localIndex = currentIndex.value - rowNumber(0) + 1
  currentIndex.value = -1
  await nextTick()
  const trigger = tableBody.value?.querySelectorAll<HTMLButtonElement>('.rt__action button')[localIndex]
  trigger?.focus({ preventScroll: true })
  trigger?.scrollIntoView?.({ block: 'nearest', inline: 'nearest' })
}
function showDetail(index: number) {
  currentIndex.value = index
  copied.value = ''
}
const copied = ref('')
async function copyRow() {
  const row = detail.value
  try {
    await navigator.clipboard.writeText(JSON.stringify(row, null, 2))
    if (detail.value !== row) return
    copied.value = '已复制'
  } catch {
    if (detail.value !== row) return
    copied.value = '未能复制，请手动选择字段'
  }
}
function download(onlySelected = false) {
  const output = results.value
    .filter((row) => !onlySelected || selected.value.has(row))
    .map((row) => Object.fromEntries(cols.value.map((c) => [c, row[c]])))
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([JSON.stringify(output, null, 2)], { type: 'application/json' }))
  link.download = 'results.json'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}
</script>

<template>
  <div class="rt" :class="{ frozen }" role="region" :aria-label="caption ?? '结果表格'" tabindex="0">
    <div class="rt__tools">
      <input
        type="search"
        aria-label="筛选已加载数据"
        v-model="query"
        :placeholder="serverPage ? '仅筛选本页记录' : '筛选已加载数据'"
      />
      <select v-if="cols.length > 1" v-model="field" aria-label="筛选字段">
        <option value="">全部可见字段</option>
        <option v-for="c in cols" :key="c" :value="c">{{ c }}</option>
      </select>
      <details v-if="allCols.length > 1">
        <summary>
          列设置<span v-if="hidden.length"> · 隐藏 {{ hidden.length }}</span>
        </summary>
        <div class="rt__options">
          <button v-if="hidden.length" type="button" class="link" @click="hidden = []">显示全部列</button>
          <label v-for="c in allCols.slice(1)" :key="c"
            ><input
              type="checkbox"
              :checked="!hidden.includes(c)"
              @change="hidden = hidden.includes(c) ? hidden.filter((v) => v !== c) : [...hidden, c]"
            />
            {{ c }}</label
          >
        </div>
      </details>
      <details>
        <summary>我的视图</summary>
        <div class="rt__options">
          <label class="rt__desktop"><input type="checkbox" v-model="frozen" />固定首列</label>
          <button class="link rt__desktop" @click="widths = {}">重置列宽</button>
          <input
            aria-label="视图名称"
            v-model.trim="name"
            maxlength="30"
            placeholder="视图名称，仅本次会话"
            @keydown.enter="takeActionKey($event) && saveView()"
          />
          <button class="link" :disabled="!name" @click="saveView">
            {{ views.has(name) ? '更新视图' : '保存视图' }}
          </button>
          <p role="status" class="rt__notice" v-if="viewNotice">{{ viewNotice }}</p>
          <div class="rt__saved" v-for="[k, v] in views" :key="k">
            <button class="link" @click="apply(k, v)" :aria-label="'应用视图 ' + k">{{ k }}</button>
            <button class="link" @click="removeView(k)" :aria-label="'移除视图 ' + k">移除</button>
          </div>
        </div>
      </details>
      <SizeSelect v-if="!serverPage && rows.length > 10" v-model="listSize" />
      <button type="button" class="btn btn--ghost" v-if="selected.size" @click="download(true)">
        导出已选 {{ selected.size }} 条
      </button>
      <span role="status">{{ results.length }} / {{ rows.length }} 条{{ serverPage ? '（本页）' : '' }}</span>
      <button v-if="selected.size" type="button" class="link" @click="selected.clear()">清空选择</button>
      <button v-if="sort" type="button" class="link" @click="sort = ''">取消排序</button>
      <button v-if="query" class="btn btn--ghost" @click="query = ''">清除筛选</button>
      <button type="button" class="btn btn--ghost" :disabled="!results.length" @click="download()">
        导出筛选结果 JSON
      </button>
    </div>
    <div class="rt__mobile-sort">
      <select aria-label="排序字段" :value="sort" @change="chooseSort">
        <option value="">原始顺序</option>
        <option v-for="c in cols" :key="c" :value="c">按{{ c }}排序</option>
      </select>
      <button
        type="button"
        v-if="hasBlanks"
        class="link"
        :aria-expanded="showEmpty"
        @click="showEmpty = !showEmpty"
      >
        {{ showEmpty ? '收起空值' : '显示空值' }}
      </button>
      <button type="button" class="link" v-if="sort" @click="direction = -direction">
        {{ direction === 1 ? '升序 ↑' : '降序 ↓' }}
      </button>
    </div>
    <div class="rt__scroll" tabindex="0" aria-label="横向浏览结果">
      <table class="rt__table">
        <caption v-if="caption" class="rt__caption">
          {{
            caption
          }}
        </caption>
        <thead>
          <tr>
            <th class="rt__select">
              <label
                ><input
                  type="checkbox"
                  aria-label="选择本页"
                  :checked="allChecked"
                  :disabled="!items.length"
                  :indeterminate="someChecked && !allChecked"
                  @change="selectPage"
                /><span class="rt__mobile">选择本页</span></label
              >
            </th>
            <th
              v-for="c in cols"
              :key="c"
              scope="col"
              class="rt__th"
              :style="style(c)"
              :aria-sort="sort === c ? (direction === 1 ? 'ascending' : 'descending') : 'none'"
            >
              <button
                type="button"
                class="rt__order"
                title="点击依次切换升序、降序和原始顺序"
                @click="order(c)"
              >
                {{ c
                }}<span aria-hidden="true">{{
                  sort === c ? (direction === 1 ? ' ↑' : ' ↓') : ''
                }}</span></button
              ><i class="resize" title="拖动调整列宽" @pointerdown.prevent="resize($event, c)" />
            </th>
            <th class="rt__action">操作</th>
          </tr>
        </thead>
        <tbody ref="tableBody">
          <tr v-for="(row, i) in items" :key="i" class="rt__tr" :class="{ marked: selected.has(row) }">
            <td class="rt__select">
              <label
                ><input
                  type="checkbox"
                  :aria-label="'选择第 ' + rowNumber(i) + ' 行'"
                  v-model="selected"
                  :value="row"
                /><span class="rt__mobile">第 {{ rowNumber(i) }} 条</span></label
              >
            </td>
            <td
              v-for="c in cols"
              :key="c"
              class="rt__td"
              :class="{ rt__blank: !showEmpty && optionalBlank(row, c) }"
              :style="style(c)"
              :title="fmt(row[c])"
              :data-label="c"
            >
              <span class="rt__value">
                <slot v-if="c === cols[0]" name="first" :row="row">{{ fmt(row[c]) }}</slot
                ><template v-else>{{ fmt(row[c]) }}</template></span
              >
            </td>
            <td class="rt__action">
              <button
                type="button"
                class="link"
                :aria-label="'查看第 ' + rowNumber(i) + ' 条详情'"
                @click="showDetail(rowNumber(i) - 1)"
              >
                详情
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-if="!results.length" class="rt__empty" role="status">
      {{ query ? '已加载的数据中没有匹配结果，请修改或清除筛选。' : '暂无数据' }}
    </p>
    <Drawer v-if="detail" title="记录详情" @close="closeDetail"
      ><div class="stack rt__detail" ref="detailBody">
        <div class="line rt__pager" v-if="results.length > 1">
          <button type="button" class="btn btn--ghost" :disabled="currentIndex <= 0" @click="moveDetail(-1)">
            上一条
          </button>
          <span role="status"
            >{{ serverPage ? '本页 ' : '' }}{{ currentIndex + 1 }} / {{ results.length }}</span
          >
          <button
            type="button"
            class="btn btn--ghost"
            :disabled="currentIndex >= results.length - 1"
            @click="moveDetail(1)"
          >
            下一条
          </button>
        </div>
        <div v-for="c in allCols" :key="c" class="divider">
          <small>{{ c }}</small>
          <p>{{ fmt(detail[c]) }}</p>
        </div>
        <button type="button" class="btn btn--ghost" @click="copyRow">{{ copied || '复制完整记录' }}</button>
      </div>
      <!-- 翻条时销毁上一条的版本、引用及其请求，保留抽屉本身和翻条控件。 -->
      <div :key="currentIndex">
        <slot name="detail" :row="detail" :dismiss="dismissDetail" />
      </div>
    </Drawer>
    <PageNav
      v-if="!serverPage"
      :size="listSize"
      :label="caption || '结果'"
      :page="page"
      :count="results.length"
      @change="go"
    />
  </div>
</template>

<style scoped>
.rt .rt__action {
  position: sticky;
  right: 0;
  width: var(--space-8);
  min-width: var(--unit-56);
  background: var(--surface);
  padding: var(--space-2);
  text-align: center;
  box-shadow: -1px 0 var(--border);
}
.rt .rt__select {
  min-width: var(--space-6);
  width: var(--unit-36);
  padding: var(--unit-6);
  text-align: center;
}
.rt__options {
  display: flex;
  flex-wrap: wrap;
}
.rt__action button {
  color: var(--primary);
  background: none;
  border: 0;
  cursor: pointer;
}

.rt__scroll {
  overflow: auto;
  max-width: 100%;
}
.rt__tools {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-3);
}
.rt__empty {
  padding: var(--space-4);
  text-align: center;
  color: var(--text-muted);
}
.rt__tools input:not([type='checkbox']) {
  flex: 1 1 var(--card-min);
  min-width: 0;
  border: 1px solid var(--border);
  color: var(--text);
  background: var(--surface);
  border-radius: var(--radius-sm);
  padding: var(--space-2);
  max-width: 100%;
}
.rt__order {
  cursor: pointer;
  font: inherit;
  color: inherit;
  background: none;
  border: 0;
  padding: 0;
}

.rt {
  width: 100%;
  container: records / inline-size;
  min-width: 0;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--surface);
}
.rt:focus-visible {
  outline: none;
  box-shadow: 0 0 0 3px var(--primary-border);
}
.rt__table {
  border-collapse: collapse;
  width: 100%;
  font-size: var(--fs-sm);
}
.rt__caption {
  padding: var(--space-2) var(--space-3);
  font-size: var(--fs-xs);
  color: var(--text-subtle);
  text-align: left;
}
.rt__th {
  position: sticky;
  top: 0;
  z-index: 1;
  padding: var(--space-2) var(--space-3);
  text-align: left;
  font-weight: var(--fw-semibold);
  color: var(--text-muted);
  background: var(--surface-2);
  border-bottom: 1px solid var(--border);
  white-space: nowrap;
}
.rt__td {
  padding: var(--space-2) var(--space-3);
  color: var(--text);
  border-bottom: 1px solid var(--border);
  max-width: 32ch;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--font-mono);
  font-size: var(--fs-xs);
}
.rt__tr:hover .rt__td {
  background: var(--surface-2);
}
.rt__tr:last-child .rt__td {
  border-bottom: none;
}
.resize {
  position: absolute;
  inset: 0 0 0 auto;
  width: var(--space-2);
  cursor: col-resize;
  touch-action: none;
  border-right: 1px solid var(--border);
}
@container records (min-width: 641px) {
  .frozen :is(td, th):nth-child(2) {
    position: sticky;
    left: 0;
    background: var(--surface);
    z-index: 2;
  }
}

.rt__mobile-sort,
.rt__mobile {
  display: none;
}
.rt__options,
.rt__tools details,
.rt__tools select {
  min-width: 0;
  max-width: 100%;
  overflow-wrap: anywhere;
}
.rt__tools summary {
  cursor: pointer;
  color: var(--text-muted);
  padding: var(--space-2);
}
.rt__options {
  background: var(--surface-2);
  padding: var(--space-3);
  border-radius: var(--radius-sm);
  gap: var(--space-3);
}
.rt__options label,
.rt__select label {
  display: inline-flex;
  gap: var(--space-2);
  align-items: center;
  cursor: pointer;
}
.rt__tools details[open] {
  flex-basis: 100%;
}
.rt__tools [role='status'] {
  color: var(--text-muted);
  font-size: var(--fs-sm);
}
.rt__notice {
  flex-basis: 100%;
}
.rt__saved {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  border: 1px solid var(--border);
  background: var(--surface);
  border-radius: var(--radius-sm);
  padding: var(--space-1) var(--space-2);
  max-width: 100%;
}
.rt__saved button {
  overflow-wrap: anywhere;
  white-space: normal;
}
.rt__saved button:last-child {
  flex: none;
  color: var(--text-muted);
}
.rt__detail p {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.rt__detail .divider {
  display: grid;
  gap: var(--space-1);
}
.rt__detail .rt__pager {
  justify-content: space-between;
}
@container records (max-width:640px) {
  .rt__tools {
    padding: var(--space-3);
    gap: var(--space-2);
  }
  .rt__tools > input[type='search'] {
    flex-basis: 100%;
  }
  .rt__tools select {
    flex: 1 1 auto;
  }
  .rt__tools summary {
    padding: var(--space-1) 0;
  }
  .rt__mobile-sort {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space-2);
    align-items: center;
    padding-inline: var(--space-3);
  }
  .rt__mobile-sort select {
    min-width: 0;
    flex: 1;
  }
  .rt__mobile-sort button {
    flex: none;
  }
  .rt__mobile {
    display: inline;
  }
  .rt tbody .rt__td.rt__blank,
  .rt .rt__options .rt__desktop,
  .rt .rt__th,
  .rt thead .rt__action {
    display: none;
  }
  .rt__table,
  .rt thead,
  .rt thead tr,
  .rt tbody,
  .rt__caption {
    display: block;
  }
  .rt__table {
    white-space: normal;
  }
  .rt .rt__select,
  .rt .rt__action {
    position: static;
    width: auto;
    min-width: 0;
    box-shadow: none;
    text-align: left;
    border: 0;
    padding: var(--space-2) var(--space-3);
    background: transparent;
  }
  .rt thead .rt__select {
    display: block;
    margin-top: var(--space-2);
  }
  .rt tbody {
    display: grid;
    gap: var(--space-3);
    padding: var(--space-2);
    background: var(--surface-2);
  }
  .rt tbody:empty {
    display: none;
  }
  .rt .rt__tr {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    min-width: 0;
    border: 1px solid var(--border);
    border-radius: var(--radius);
    background: var(--surface);
    overflow: hidden;
  }
  .rt .rt__tr.marked {
    border-color: var(--primary);
  }
  .rt .rt__action {
    grid-area: 1/2;
    align-self: center;
  }
  .rt .rt__select {
    align-self: center;
    color: var(--text-muted);
    font-size: var(--fs-sm);
  }
  .rt .rt__select label,
  .rt .rt__action button {
    min-height: var(--unit-28);
  }
  .rt .rt__td {
    grid-column: 1/-1;
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 2fr);
    gap: var(--space-2);
    padding: var(--space-2) var(--space-3);
    border: 0;
    border-top: 1px solid var(--border);
    white-space: normal;
    font-family: inherit;
    font-size: var(--fs-sm);
    overflow-wrap: anywhere;
  }
  /* 桌面拖动列宽后，切换到卡片仍按容器排版。 */
  .rt .rt__td {
    max-width: none !important;
    min-width: 0 !important;
    width: auto !important;
  }
  .rt__td::before {
    content: attr(data-label);
    color: var(--text-muted);
  }
  .rt__td:nth-child(2) .rt__value {
    font-weight: var(--fw-semibold);
    color: var(--text);
  }
  .rt__value {
    min-width: 0;
    display: -webkit-box;
    -webkit-line-clamp: 3;
    -webkit-box-orient: vertical;
    overflow: hidden;
  }
}
</style>
