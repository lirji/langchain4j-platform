// 编辑中的候选词和内层控件已处理的事件，留给原控件与浏览器。
export function isInputPending(event: KeyboardEvent): boolean {
  return event.defaultPrevented || event.isComposing || event.keyCode === 229
}

export function isPlainKey(event: KeyboardEvent): boolean {
  return !isInputPending(event) && !event.altKey && !event.metaKey && !event.shiftKey && !event.ctrlKey
}

/** 仅在已匹配 Enter、Space 或 Escape 的动作上调用。方向键浏览仍允许长按。 */
export function takeActionKey(event: KeyboardEvent): boolean {
  if (!isPlainKey(event)) return false
  event.preventDefault()
  return !event.repeat
}

/** 表单的正常回车交给浏览器决定先选候选项还是提交，只拦截重复和额外修饰键。 */
export function guardFormEnter(event: KeyboardEvent): void {
  if (!isInputPending(event) && (event.repeat || !isPlainKey(event))) event.preventDefault()
}
