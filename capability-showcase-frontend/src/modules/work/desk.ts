import { inject, provide, shallowRef, watch, type InjectionKey } from 'vue'
import { useKnowledgeScope } from '../rag/useKnowledgeScope'

// 工作内容只在当前页面会话中保留，身份变化时换掉整个容器，旧组件的卸载回调无法写入新容器。
type Store = Map<string, unknown>
const key: InjectionKey<() => Store> = Symbol('desk')
export function provideDesk() {
  const state = shallowRef<Store>(new Map())
  provide(key, () => state.value)
  watch(
    useKnowledgeScope(),
    () => {
      state.value = new Map()
    },
    { flush: 'sync' },
  )
}
export function useDesk<T>(name: string, create: () => T): T {
  const state = inject(key, () => new Map())()
  if (!state.has(name)) state.set(name, create())
  return state.get(name) as T
}
