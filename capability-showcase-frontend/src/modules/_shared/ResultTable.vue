<script setup lang="ts">
/**
 * 通用「行集 → 表格」展示组件（领域工作台复用）。
 * 输入为一组行对象；列由行键并集推导（或显式传入）。纯展示，横向可滚动、AA 语义化表格。
 * 值为对象/数组时以紧凑 JSON 呈现；null/undefined 显示为「—」。不臆造任何字段。
 */
import { usePageSize } from '../work/preferences'
const listSize = usePageSize()
import { computed, ref, watch } from 'vue'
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
const detail = ref<Record<string, unknown>>()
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
watch([query, sort, direction, field], () => go(1))
watch([query, field, hidden, () => props.rows], () => {
  selected.value.clear()
  detail.value = undefined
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
function apply(v: View) {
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
function showDetail(row: Record<string, unknown>) {
  detail.value = row
  copied.value = ''
}
const copied = ref('')
async function copyRow() {
  try {
    await navigator.clipboard.writeText(JSON.stringify(detail.value, null, 2))
    copied.value = '已复制'
  } catch {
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
      <input type="search" aria-label="筛选已加载数据" v-model="query" placeholder="筛选已加载数据" />
      <details v-if="allCols.length > 1">
        <summary>列设置</summary>
        <div class="rt__options">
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
          <label><input type="checkbox" v-model="frozen" />固定首列</label>
          <button class="link" @click="widths = {}">重置列宽</button>
          <input aria-label="视图名称" v-model.trim="name" maxlength="30" placeholder="仅本次会话" />
          <button class="link" :disabled="!name" @click="views.set(name, snapshot())">
            {{ views.has(name) ? '更新视图' : '保存视图' }}
          </button>
          <div v-for="[k, v] in views" :key="k">
            <button class="link" @click="apply(v)">{{ k }}</button>
            <button class="link" @click="views.delete(k)">移除</button>
          </div>
        </div>
      </details>
      <select v-if="cols.length > 1" v-model="field" aria-label="筛选字段">
        <option value="">全部可见字段</option>
        <option v-for="c in cols" :key="c" :value="c">{{ c }}</option>
      </select>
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
              <input type="checkbox" aria-label="选择本页" :checked="allChecked" :disabled="!items.length" :indeterminate="someChecked && !allChecked" @change="selectPage" />
            </th>
            <th
              v-for="c in cols"
              :key="c"
              scope="col"
              class="rt__th"
              :style="style(c)"
              :aria-sort="sort === c ? (direction === 1 ? 'ascending' : 'descending') : 'none'"
            >
              <button type="button" class="rt__order" title="点击依次切换升序、降序和原始顺序" @click="order(c)">
                {{ c
                }}<span aria-hidden="true">{{
                  sort === c ? (direction === 1 ? ' ↑' : ' ↓') : ''
                }}</span></button
              ><i class="resize" title="拖动调整列宽" @pointerdown.prevent="resize($event, c)" />
            </th>
            <th class="rt__action">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, i) in items" :key="i" class="rt__tr" :class="{ marked: selected.has(row) }">
            <td class="rt__select">
              <input
                type="checkbox"
                :aria-label="'选择第 ' + (i + 1) + ' 行'"
                v-model="selected"
                :value="row"
              />
            </td>
            <td v-for="c in cols" :key="c" class="rt__td" :style="style(c)" :title="fmt(row[c])">
              <slot v-if="c === cols[0]" name="first" :row="row">{{ fmt(row[c]) }}</slot
              ><template v-else>{{ fmt(row[c]) }}</template>
            </td>
            <td class="rt__action">
              <button type="button" class="link" @click="showDetail(row)">详情</button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-if="!results.length" class="rt__empty" role="status">
      {{ query ? '已加载的数据中没有匹配结果，请修改或清除筛选。' : '暂无数据' }}
    </p>
    <Drawer v-if="detail" title="记录详情" @close="detail = undefined"
      ><div class="stack">
        <div v-for="c in allCols" :key="c" class="divider">
          <small>{{ c }}</small>
          <p>{{ fmt(detail[c]) }}</p>
        </div>
        <button type="button" class="btn btn--ghost" @click="copyRow">{{ copied || '复制完整记录' }}</button>
      </div>
      <div @click="detail = undefined"><slot name="detail" :row="detail" /></div
    ></Drawer>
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
  width: 64px;
  min-width: 60px;
  background: var(--surface);
  padding: 8px;
  text-align: center;
  box-shadow: -1px 0 var(--border);
}
.rt .rt__select {
  min-width: 30px;
  width: 34px;
  padding: 6px;
  text-align: center;
}
.rt__options {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  max-width: 360px;
}
.rt__tools select {
  max-width: 170px;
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
  gap: 10px;
  padding: 12px;
}
.rt__empty {
  padding: 20px;
  text-align: center;
  color: var(--text-muted);
}
.rt__tools input {
  flex: 1 1 200px;
  min-width: 0;
  border: 1px solid var(--border);
  color: var(--text);
  background: var(--surface);
  border-radius: 6px;
  padding: 7px;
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
  overflow-x: auto;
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
/* 手机档：单元格截断收紧，减少横滚距离 */
@media (max-width: 640px) {
  .rt__td {
    max-width: 24ch;
  }
}
.resize {
  position: absolute;
  inset: 0 0 0 auto;
  width: 7px;
  cursor: col-resize;
  touch-action: none;
  border-right: 1px solid var(--border);
}
@media (min-width: 720px) {
  .frozen :is(td, th):nth-child(2) {
    position: sticky;
    left: 0;
    background: var(--surface);
    z-index: 2;
  }
}
</style>
