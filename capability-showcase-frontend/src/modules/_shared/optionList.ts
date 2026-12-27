import type { ObjectDirective } from 'vue'

// 用于独立单选列表。方向键只浏览候选，Enter 和空格由原生按钮确认，避免浏览时发起详情请求。
function options(list: HTMLElement) {
  return Array.from(list.querySelectorAll<HTMLButtonElement>('button[role="option"]:enabled'))
}

function sync(list: HTMLElement, focused: Element | null = document.activeElement) {
  const items = options(list)
  const current = items.find(item => item === focused) ??
    items.find(item => item.getAttribute('aria-selected') === 'true') ?? items[0]
  for (const item of items) item.tabIndex = item === current ? 0 : -1
}

function move(event: KeyboardEvent) {
  if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || event.isComposing) return
  const list = event.currentTarget as HTMLElement
  const items = options(list)
  const index = items.findIndex(item => item === event.target)
  if (index < 0) return
  let next = index
  switch (event.key) {
    case 'ArrowUp': next = Math.max(0, index - 1); break
    case 'ArrowDown': next = Math.min(index + 1, items.length - 1); break
    case 'Home': next = 0; break
    case 'End': next = items.length - 1; break
    default: return
  }
  event.preventDefault()
  items[next]?.focus()
}

function focusChanged(event: FocusEvent) {
  const target = event.type === 'focusin' ? event.target : event.relatedTarget
  sync(event.currentTarget as HTMLElement, target instanceof Element ? target : null)
}

export const vOptionList: ObjectDirective<HTMLElement> = {
  mounted(list) {
    sync(list)
    list.addEventListener('keydown', move)
    list.addEventListener('focusin', focusChanged)
    list.addEventListener('focusout', focusChanged)
  },
  updated(list) {
    sync(list)
  },
  beforeUnmount(list) {
    list.removeEventListener('keydown', move)
    list.removeEventListener('focusin', focusChanged)
    list.removeEventListener('focusout', focusChanged)
  },
}
