import { computed, watch, type Ref } from 'vue'
import type { RouteLocationNormalizedLoaded } from 'vue-router'
import type { Asset } from './assets'

// 列表可包含草稿。仅核对本页可见记录，不用同名项或另一个发布版本替代。
export function useSearchTarget(
  route: RouteLocationNormalizedLoaded,
  term: Ref<string>,
  page: () => Asset[] | undefined,
  reset: (term: string) => void,
) {
  const path = route.path
  const target = computed(() =>
    typeof route.query.asset === 'string' && term.value === route.query.term ? route.query.asset : '',
  )
  const missing = computed(() => {
    const rows = page()
    return !!target.value && !!rows && !rows.some((item) => item.id === target.value)
  })
  watch([() => route.query.term, () => route.query.asset], ([value]) => {
    if (route.path === path) reset(typeof value === 'string' ? value.trim() : '')
  })
  return { target, missing }
}
