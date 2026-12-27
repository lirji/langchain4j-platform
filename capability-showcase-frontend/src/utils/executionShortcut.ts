/**
 * 只处理当前编辑区的明确执行与停止按键。输入法确认和子控件已消费的事件留给原控件。
 * 长按执行键时阻止原生按钮再次收到 Enter，避免上一次请求刚结束便被重发。
 */
export function executionShortcut(event: KeyboardEvent, running: boolean): 'run' | 'stop' | undefined {
  if (event.defaultPrevented || event.isComposing || event.keyCode === 229 || event.altKey || event.shiftKey) return
  if (event.key === 'Enter' && event.metaKey !== event.ctrlKey) {
    event.preventDefault()
    if (!event.repeat && !running) return 'run'
  } else if (event.key === 'Escape' && running && !event.repeat && !event.metaKey && !event.ctrlKey) {
    event.preventDefault()
    return 'stop'
  }
}
