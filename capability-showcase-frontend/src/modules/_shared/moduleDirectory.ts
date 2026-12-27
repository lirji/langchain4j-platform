import { inject, nextTick, provide, shallowRef, watch, type InjectionKey, type Ref } from 'vue'
import { scrollIntoMain } from '../../utils/scroll'

interface Section {
  element: HTMLElement
  label: string
  expand: () => void
}

// 每个模块实例独立维护可见分区，按目录实际挂载的能力注册，切换身份后不保留旧节点。
function createDirectory() {
  const nav = shallowRef<HTMLElement>()
  const entries = shallowRef<Section[]>([])
  const latest = shallowRef<HTMLElement>()
  const register = (label: string, node: Ref<HTMLElement | undefined>, expand = () => {}) => {
    watch(node, (element, _, cleanup) => {
      if (!element) return
      const entry = { element, label, expand }
      entries.value = [...entries.value, entry].sort((a, b) =>
        a.element.compareDocumentPosition(b.element) & Node.DOCUMENT_POSITION_FOLLOWING ? -1 : 1)
      cleanup(() => { entries.value = entries.value.filter(x => x !== entry) })
    }, { flush: 'post' })
  }
  function track(node: Ref<HTMLElement | undefined>, outcome: () => unknown) {
    watch([node, outcome], ([element, value], _, cleanup) => {
      if (!element || !value) return
      latest.value = element
      cleanup(() => { if (latest.value === element) latest.value = undefined })
    }, { flush: 'post' })
  }
  async function jump(target?: HTMLElement) {
    if (!target) return
    const section = entries.value.find(entry => entry.element.contains(target))
    section?.expand()
    await nextTick()
    if (!target.isConnected) return
    // 复杂分区的表单可能超过整屏，最近结果应落到本次输出而不是表单开头。
    const output = target === latest.value
      ? target.querySelector<HTMLElement>('[data-section-output]') : null
    const destination = output ?? target
    destination.focus({ preventScroll: true })
    scrollIntoMain(destination, { behavior: 'auto' })
  }
  return { nav, entries, latest, register, track, jump, back: () => jump(nav.value) }
}
const key: InjectionKey<ReturnType<typeof createDirectory>> = Symbol('module-directory')
export function provideModuleDirectory() {
  const directory = createDirectory()
  provide(key, directory)
  return directory
}
export const useModuleDirectory = () => inject(key, null)
