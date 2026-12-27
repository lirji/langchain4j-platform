/** 水平页签及互斥模式组只有选中项在 Tab 顺序中，禁用的选项不参与循环。 */
export function moveSelection(event: KeyboardEvent) {
  if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || event.isComposing) return
  const group = event.currentTarget as HTMLElement
  const options = Array.from(group.querySelectorAll<HTMLButtonElement>(
    'button:is([role="tab"], [aria-pressed]):not(:disabled)',
  ))
  const at = options.indexOf(event.target as HTMLButtonElement)
  if (at < 0) return
  const last = options.length - 1
  const next = event.key === 'Home' ? 0 : event.key === 'End' ? last
    : event.key === 'ArrowRight' ? (at + 1) % options.length
    : event.key === 'ArrowLeft' ? (at + last) % options.length : -1
  if (next < 0) return
  event.preventDefault()
  if (next === at) return
  options[next].focus()
  options[next].click()
}
