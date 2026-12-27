import { cycleTab } from '../../composables/useFocusTrap'
import { watch, inject, onScopeDispose, provide, useId, type InjectionKey } from 'vue'

type ConfirmOptions = { back?: string; trigger?: EventTarget | null }
type Confirm = (message: string, action: string, signal: AbortSignal, back?: string) => Promise<boolean>
const key: InjectionKey<Confirm> = Symbol()

export function provideConfirmation() {
  const prefix = useId()
  let index = 0
  provide(
    key,
    (message, action, signal, back = '取消') =>
      new Promise<boolean>((resolve) => {
        if (signal.aborted) return resolve(false)
        const dialog = document.createElement('dialog')
        if (!dialog.showModal) return resolve(window.confirm(message))
        dialog.onkeydown = (event) => cycleTab(event, dialog)
        dialog.className = 'work confirm-box'
        const header = document.createElement('div')
        header.className = 'confirm-heading'
        const heading = document.createElement('h2')
        const hint = document.createElement('span')
        hint.setAttribute('aria-hidden', 'true')
        hint.hidden = true
        hint.textContent = '可滚动查看'
        header.append(heading, hint)
        const body = document.createElement('p')
        const actions = document.createElement('div')
        const id = prefix + '-confirm-' + ++index
        heading.id = id + '-title'
        heading.textContent = '请核对操作'
        body.id = id + '-message'
        body.textContent = message
        dialog.setAttribute('aria-labelledby', heading.id)
        dialog.setAttribute('aria-describedby', body.id)
        actions.className = 'row'

        // 短说明不增加 Tab 停靠点。窗口缩放或横竖屏切换后重新判断正文能否完全读到。
        function syncScroll() {
          const overflow = body.scrollHeight > body.clientHeight + 1
          hint.hidden = !overflow
          if (overflow) body.tabIndex = 0
          else body.removeAttribute('tabindex')
        }
        const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(syncScroll)
        function finish(accepted: boolean) {
          observer?.disconnect()
          signal.removeEventListener('abort', cancel)
          dialog.onclose = null
          if (dialog.open) dialog.close()
          dialog.remove()
          resolve(accepted)
        }
        function cancel() {
          finish(false)
        }
        signal.addEventListener('abort', cancel, { once: true })
        dialog.onclose = cancel
        dialog.oncancel = (event) => {
          event.preventDefault()
          cancel()
        }
        for (const ok of [false, true]) {
          const button = document.createElement('button')
          button.type = 'button'
          button.className = 'btn ' + (ok ? 'btn--primary' : 'btn--ghost')
          button.textContent = ok ? action : back
          button.autofocus = !ok
          button.onclick = () => finish(ok)
          actions.append(button)
        }
        dialog.append(header, body, actions)
        document.body.append(dialog)
        dialog.showModal()
        // Firefox 可能为新正文恢复前一次核对的末行。只在打开时归位，缩放时保留阅读进度。
        body.scrollTop = 0
        syncScroll()
        observer?.observe(body)
      }),
  )
}

// 路由或身份变更后，旧视图的二次确认不能继续执行。
export function useConfirmation() {
  const ask = inject(key, null)
  const life = new AbortController()
  onScopeDispose(() => life.abort())
  return (message: string, action: string, { back, trigger }: ConfirmOptions = {}) => {
    if (life.signal.aborted) return false
    // WebKit 指针点击按钮后焦点可能仍在外层抽屉。让原生对话框记住真正的发起控件。
    if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus({ preventScroll: true })
    return ask ? ask(message, action, life.signal, back) : window.confirm(message)
  }
}

export function usePendingChanges(pending: () => boolean) {
  watch(
    pending,
    (active, _, cleanup) => {
      if (!active) return
      function warn(event: BeforeUnloadEvent) {
        event.preventDefault()
        event.returnValue = ''
      }
      window.addEventListener('beforeunload', warn)
      cleanup(() => window.removeEventListener('beforeunload', warn))
    },
    { immediate: true },
  )
}
