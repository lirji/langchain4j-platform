import { computed, ref, watch } from 'vue'

export const pageSize = 10

/** 对已筛选、排序的数据分页。后台刷新时保留当前位置，记录变少时退到有效页。 */
export function usePagination<T>(rows: () => readonly T[]) {
  const page = ref(1)
  const count = computed(() => rows().length)
  const last = computed(() => Math.max(1, Math.ceil(count.value / pageSize)))
  function go(value: number) {
    page.value = Math.max(1, Math.min(last.value, value))
  }
  watch(last, () => go(page.value))
  const items = computed(() => {
    const start = (page.value - 1) * pageSize
    return rows().slice(start, start + pageSize)
  })
  function locate(index: number) {
    go(Math.floor(index / pageSize) + 1)
  }
  return { page, items, go, locate }
}
