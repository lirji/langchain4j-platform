import { nextTick, ref } from 'vue'

/** 登录和注册共用。短屏内提示可能出现在提交按钮的另一端，重复提交同一错误也需要重新定位。 */
export function useAuthFeedback() {
  const errorMsg = ref('')
  const errorEl = ref<HTMLElement>()
  function reportError(message: string) {
    errorMsg.value = message
    const active = document.activeElement
    void nextTick(() => {
      const el = errorEl.value
      if (!el?.isConnected || errorMsg.value !== message || active !== document.activeElement) return
      const rect = el.getBoundingClientRect()
      const top = window.visualViewport?.offsetTop ?? 0
      const height = window.visualViewport?.height ?? window.innerHeight
      if (rect.top >= top && rect.bottom <= top + height) return
      el.focus({ preventScroll: true })
      el.scrollIntoView({ block: 'center' })
    })
  }
  return { errorMsg, errorEl, reportError }
}
