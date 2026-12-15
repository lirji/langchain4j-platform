import { computed, ref, watch, type Ref } from 'vue'

export const pageSize = 10

/** 对已筛选、排序的数据分页。后台刷新时保留当前位置，记录变少时退到有效页。 */
export function usePagination<T>(rows: () => readonly T[], size: Readonly<Ref<number>> = ref(pageSize)) {
  const page = ref(1)
  const count = computed(() => rows().length)
  const last = computed(() => Math.max(1, Math.ceil(count.value / size.value)))
  function go(value: number) {
    page.value = Math.max(1, Math.min(last.value, value))
  }
  watch(size, () => go(1))
  watch(last, () => go(page.value))
  const items = computed(() => {
    const start = (page.value - 1) * size.value
    return rows().slice(start, start + size.value)
  })
  function locate(index: number) {
    go(Math.floor(index / size.value) + 1)
  }
  return { page, items, go, locate }
}
