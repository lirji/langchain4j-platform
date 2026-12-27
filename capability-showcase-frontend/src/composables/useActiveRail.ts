import { watch, type Ref, type WatchSource } from 'vue'

/** 只水平移动当前标签栏，保留主区、列表和消息区各自的阅读位置。 */
export function useActiveRail(host: Ref<HTMLElement | undefined>, selector: string, sources: WatchSource[]) {
  function align() {
    const rail = host.value
    const tab = rail?.querySelector<HTMLElement>(selector)
    if (!rail || !tab || rail.scrollWidth <= rail.clientWidth) return
    const left = rail.getBoundingClientRect().left + rail.clientLeft
    const css = getComputedStyle(rail)
    const start = left + parseFloat(css.paddingLeft)
    const end = left + rail.clientWidth - parseFloat(css.paddingRight)
    const bounds = tab.getBoundingClientRect()
    const delta = bounds.left < start ? bounds.left - start : Math.max(0, bounds.right - end)
    if (delta) rail.scrollLeft += delta
  }
  watch([host, ...sources], align, { flush: 'post' })
  watch(host, (rail, _, cleanup) => {
    if (!rail) return
    // 同一帧先放宽再缩回时，浏览器会把 scrollLeft 归零，观察器可能只收到相同的最终宽度。
    window.addEventListener('resize', align)
    const observer = typeof ResizeObserver === 'undefined' ? undefined : new ResizeObserver(align)
    observer?.observe(rail)
    cleanup(() => {
      observer?.disconnect()
      window.removeEventListener('resize', align)
    })
  }, { flush: 'post' })
}
