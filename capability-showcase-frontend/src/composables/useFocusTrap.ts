import { nextTick, onScopeDispose, watch, type Ref } from 'vue'

/**
 * 浮层焦点陷阱：当 active 为真时，把 Tab 焦点圈在 container 内，
 * Esc 触发 onEscape，关闭后把焦点归还给打开前的元素。
 * 供命令面板 / 历史抽屉 / 快捷键弹窗复用。
 */
const FOCUSABLE = [
  'a[href]',
  'summary',
  '[contenteditable=true]',
  'button:not([disabled])',
  'input:not([disabled])',
  'select:not([disabled])',
  'textarea:not([disabled])',
  '[tabindex]:not([tabindex="-1"])',
].join(',')

/** 页内导航和筛选不能越过原生对话框或工作台模态层。 */
export function hasOpenDialog(): boolean {
  return !!document.querySelector('dialog[open], [aria-modal="true"]')
}

export interface FocusTrapOptions {
  /** 响应式开关（getter）。 */
  active: () => boolean
  /** 子层接管时保留入口，暂停父层的键盘处理。 */
  suspended?: () => boolean
  /** 陷阱容器。 */
  container: Ref<HTMLElement | null>
  /** Esc 回调（通常是关闭浮层）。 */
  onEscape?: () => void
  /** 打开后首个聚焦元素（默认容器内首个可聚焦元素）。 */
  initialFocus?: () => HTMLElement | null
}

function focusables(root: HTMLElement): HTMLElement[] {
  return Array.from(root.querySelectorAll<HTMLElement>(FOCUSABLE)).filter((el) =>
    el.tabIndex >= 0 && !el.matches(':disabled') && !el.closest('[inert]') &&
    el.getClientRects().length > 0 && getComputedStyle(el).visibility === 'visible',
  )
}

/** 在边界接管 Tab，内部顺序仍由浏览器处理。每次按键重查可见项，兼容筛选和折叠。 */
export function cycleTab(e: KeyboardEvent, root: HTMLElement): void {
  if (e.key !== 'Tab' || e.defaultPrevented || e.isComposing || e.keyCode === 229) return
  const items = focusables(root)
  const first = items[0]
  const last = items[items.length - 1]
  const current = document.activeElement
  if (!first || !root.contains(current) || current === (e.shiftKey ? first : last)) {
    e.preventDefault()
    ;(e.shiftKey ? last : first)?.focus()
  }
}

export function useFocusTrap(opts: FocusTrapOptions): void {
  let previouslyFocused: HTMLElement | null = null

  function onKeydown(e: KeyboardEvent): void {
    if (opts.suspended?.() || e.defaultPrevented || e.isComposing || e.keyCode === 229 || document.querySelector('dialog[open]')) return
    if (e.key === 'Escape') {
      e.preventDefault()
      opts.onEscape?.()
      return
    }
    if (opts.container.value) cycleTab(e, opts.container.value)
  }

  watch(
    opts.active,
    (open) => {
      if (open) {
        previouslyFocused = document.activeElement as HTMLElement | null
        document.addEventListener('keydown', onKeydown, true)
      } else {
        document.removeEventListener('keydown', onKeydown, true)
        if (!opts.suspended?.() && previouslyFocused?.isConnected) previouslyFocused.focus({ preventScroll: true })
        previouslyFocused = null
      }
    },
    // 互斥浮层先关后开。同步归还焦点，让新层记录原入口，避免依赖组件挂载顺序。
    { flush: 'sync', immediate: true },
  )

  // 首次打开时容器可能尚未挂载，等模板引用和按钮均就绪再移动焦点。
  watch(
    [() => opts.active() && !opts.suspended?.(), opts.container],
    ([open, root]) => {
      if (!open || !root) return
      void nextTick(() => {
        if (!opts.active() || opts.suspended?.() || opts.container.value !== root || root.contains(document.activeElement)) return
        const target = opts.initialFocus?.() ?? focusables(root)[0]
        target?.focus()
      })
    },
    { flush: 'post', immediate: true },
  )

  onScopeDispose(() => {
    document.removeEventListener('keydown', onKeydown, true)
  })
}
