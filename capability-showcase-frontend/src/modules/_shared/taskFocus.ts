import { nextTick, watch, type Ref } from 'vue'

type Control = 'primary' | 'summary' | 'checkbox'
const primary = '[data-task], [data-review]'
const record = 'tr, .task-card'

/** 展开后的记录可能高于整个工作区。放得下时同时展示编号、状态和操作，否则先保证入口可见。 */
export function focusRecord(target: HTMLElement | null | undefined) {
  if (!target?.isConnected) return
  target.focus({ preventScroll: true })
  const row = target.closest(record)
  const height = target.closest('main')?.clientHeight ?? window.innerHeight
  const anchor = row && row.getBoundingClientRect().height <= height ? row : target
  anchor.scrollIntoView?.({ block: 'nearest', inline: 'nearest' })
}

/** 任务与审批均按业务标识寻找入口，不依赖手机卡片和桌面表格的节点位置。 */
export function useTaskFocus(list: Ref<HTMLElement | undefined>, phone: Ref<boolean>) {
  function restore(id: string, control: Control = 'primary') {
    const actions = list.value?.querySelectorAll<HTMLElement>(primary)
    const entry = Array.from(actions ?? []).find(el => (el.dataset.task ?? el.dataset.review) === id)
    if (!entry) return false
    const row = entry.closest(record)
    const secondary = control === 'checkbox' ? row?.querySelector<HTMLElement>('input[type=checkbox]:enabled')
      : control === 'summary' ? row?.querySelector<HTMLElement>('.wf__summary:enabled') : null
    focusRecord(secondary ?? entry)
    return true
  }

  watch(phone, async (now) => {
    const active = document.activeElement
    if (!(active instanceof HTMLElement) || !list.value?.contains(active)) return
    const entry = active.closest(record)?.querySelector<HTMLElement>(primary)
    const id = entry?.dataset.task ?? entry?.dataset.review
    if (!id) return
    const control = active.matches('input[type=checkbox]') ? 'checkbox' :
      active.matches('.wf__summary') ? 'summary' : 'primary'
    await nextTick()
    // 只接回因整行替换而丢失的焦点。用户打开的对话框或刚选择的其他控件优先。
    if (phone.value === now && !active.isConnected && document.activeElement === document.body)
      restore(id, control)
  })
  return restore
}
