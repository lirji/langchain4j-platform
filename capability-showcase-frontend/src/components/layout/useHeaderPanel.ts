import { onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useUiStore } from '../../stores/ui'
import { takeActionKey } from '../../utils/keyboard'

/** 顶栏里的非模态面板共享相同的退出和焦点规则。Tab 离开时保留新焦点，Esc 返回常驻按钮。 */
export function useHeaderPanel() {
  const route = useRoute()
  const ui = useUiStore()
  const opened = ref(false)
  const root = ref<HTMLElement>()
  const trigger = ref<HTMLButtonElement>()

  function toggle() {
    opened.value = !opened.value
    // 部分浏览器不会自动聚焦被指针点击的按钮。
    trigger.value?.focus({ preventScroll: true })
  }
  function close() {
    opened.value = false
  }
  function dismiss() {
    if (!opened.value) return
    close()
    trigger.value?.focus({ preventScroll: true })
  }
  function escape(event: KeyboardEvent) {
    if (!opened.value || !takeActionKey(event)) return
    event.stopPropagation()
    dismiss()
  }
  function outside(event: Event) {
    // 点击后按钮可能立即替换为输入框。冒泡到 document 时，原目标虽已卸载，事件路径仍保留面板。
    if (opened.value && root.value && !event.composedPath().includes(root.value)) close()
  }
  watch(() => route.fullPath, close)
  // 订阅每一个开关，不能短路丢失订阅。新浮层记录初始焦点前先返回仍存在的入口。
  watch(
    [() => ui.cmdkOpen, () => ui.historyOpen, () => ui.shortcutsOpen, () => ui.authModalOpen, () => ui.sidebarOpen],
    states => { if (states.some(Boolean)) dismiss() },
    { flush: 'sync' },
  )
  onMounted(() => {
    document.addEventListener('click', outside)
    document.addEventListener('focusin', outside)
  })
  onUnmounted(() => {
    document.removeEventListener('click', outside)
    document.removeEventListener('focusin', outside)
  })
  return { opened, root, trigger, toggle, close, dismiss, escape }
}
