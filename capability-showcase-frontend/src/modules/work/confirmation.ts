import { cycleTab } from '../../composables/useFocusTrap'
import { watch, inject, onScopeDispose, provide, type InjectionKey } from 'vue'
const key: InjectionKey<(message: string, signal: AbortSignal) => Promise<boolean>> = Symbol()
export function provideConfirmation() {
  provide(
    key,
    (message, signal) =>
      new Promise((resolve) => {
        if (signal.aborted) return resolve(false)
        const dialog = document.createElement('dialog')
        if (!dialog.showModal) return resolve(window.confirm(message))
        dialog.onkeydown = (event) => cycleTab(event, dialog)
        dialog.className = 'work confirm-box'
        dialog.setAttribute('aria-label', '请核对操作')
        const heading = document.createElement('h2'),
          body = document.createElement('p'),
          actions = document.createElement('div')
        heading.textContent = '请核对操作'
        body.textContent = message
        actions.className = 'row'
        function close() {
          dialog.close()
          dialog.remove()
          signal.removeEventListener('abort', close)
          resolve(false)
        }
        signal.addEventListener('abort', close, { once: true })
        dialog.oncancel = (e) => {
          e.preventDefault()
          close()
        }
        for (const ok of [false, true]) {
          const b = document.createElement('button')
          b.type = 'button'
          b.className = 'btn ' + (ok ? 'btn--primary' : 'btn--ghost')
          b.textContent = ok ? '确认执行' : '取消'
          b.onclick = () => {
            resolve(ok)
            close()
          }
          actions.append(b)
        }
        dialog.append(heading, body, actions)
        document.body.append(dialog)
        dialog.showModal()
      }),
  )
}
// 路由或身份变更后，旧视图的二次确认不能继续执行。
export function useConfirmation() {
  const ask = inject(key, null)
  const life = new AbortController()
  onScopeDispose(() => life.abort())
  return (message: string) => (ask ? ask(message, life.signal) : window.confirm(message))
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
