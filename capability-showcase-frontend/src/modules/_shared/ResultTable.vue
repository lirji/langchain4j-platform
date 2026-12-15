<script setup lang="ts">
/**
 * 通用「行集 → 表格」展示组件（领域工作台复用）。
 * 输入为一组行对象；列由行键并集推导（或显式传入）。纯展示，横向可滚动、AA 语义化表格。
 * 值为对象/数组时以紧凑 JSON 呈现；null/undefined 显示为「—」。不臆造任何字段。
 */
import { computed, ref, watch } from 'vue'
import PageNav from './PageNav.vue'
import { usePagination } from './pagination'

const props = defineProps<{
  rows: Record<string, unknown>[]
  columns?: string[]
  caption?: string
}>()

const cols = computed<string[]>(() => {
  if (props.columns?.length) return props.columns
  const seen: string[] = []
  for (const row of props.rows) {
    for (const k of Object.keys(row)) if (!seen.includes(k)) seen.push(k)
  }
  return seen
})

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
  direction.value = sort.value === c ? -direction.value : 1
  sort.value = c
}
const results = computed(() => {
  const term = query.value.trim().toLowerCase()
  const rows = props.rows.filter((row) => cols.value.some((c) => fmt(row[c]).toLowerCase().includes(term)))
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
const { items, page, go } = usePagination(() => results.value)
watch([query, sort, direction], () => go(1))
function download() {
  const output = results.value.map((row) => Object.fromEntries(cols.value.map((c) => [c, row[c]])))
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([JSON.stringify(output, null, 2)], { type: 'application/json' }))
  link.download = 'results.json'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}
</script>

<template>
  <div class="rt" role="region" :aria-label="caption ?? '结果表格'" tabindex="0">
    <div class="rt__tools">
      <input type="search" aria-label="筛选已加载数据" v-model="query" placeholder="筛选已加载数据" />
      <span role="status">{{ results.length }} / {{ rows.length }} 条</span>
      <button v-if="query" class="btn btn--ghost" @click="query = ''">清除筛选</button>
      <button class="btn btn--ghost" :disabled="!results.length" @click="download">导出筛选结果 JSON</button>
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
            <th
              v-for="c in cols"
              :key="c"
              scope="col"
              class="rt__th"
              :aria-sort="sort === c ? (direction === 1 ? 'ascending' : 'descending') : 'none'"
            >
              <button class="rt__order" @click="order(c)">
                {{ c }}<span aria-hidden="true">{{ sort === c ? (direction === 1 ? ' ↑' : ' ↓') : '' }}</span>
              </button>
            </th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, i) in items" :key="i" class="rt__tr">
            <td v-for="c in cols" :key="c" class="rt__td" :title="fmt(row[c])">
              <slot v-if="c === cols[0]" name="first" :row="row">{{ fmt(row[c]) }}</slot
              ><template v-else>{{ fmt(row[c]) }}</template>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-if="!results.length" class="rt__empty">
      {{ query ? '已加载的数据中没有匹配结果，请修改或清除筛选。' : '暂无数据' }}
    </p>
    <PageNav :label="caption || '结果'" :page="page" :count="results.length" @change="go" />
  </div>
</template>

<style scoped>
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
</style>
