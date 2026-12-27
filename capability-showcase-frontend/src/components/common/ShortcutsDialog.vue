<script setup lang="ts">
import { ref } from 'vue'
import { useUiStore } from '../../stores/ui'
import { useFocusTrap } from '../../composables/useFocusTrap'

/** 快捷键帮助弹窗（⌘/）：复用命令面板的 scrim / 焦点陷阱。 */
const ui = useUiStore()
const panelEl = ref<HTMLElement | null>(null)
const closeBtn = ref<HTMLButtonElement | null>(null)

interface Shortcut {
  keys: string[]
  desc: string
}
const SHORTCUTS: Shortcut[] = [
  { keys: ['⌘', 'K'], desc: '打开命令面板' },
  { keys: ['/'], desc: '聚焦侧栏筛选' },
  { keys: ['Alt', 'J'], desc: '本页目录' },
  { keys: ['Alt', '['], desc: '上一个工作标签' },
  { keys: ['Alt', ']'], desc: '下一个工作标签' },
  { keys: ['⌘', 'J'], desc: '打开请求历史' },
  { keys: ['⌘', '/'], desc: '快捷键帮助' },
  { keys: ['⌘', '⇧', 'L'], desc: '切换主题' },
  { keys: ['⌘', '⇧', 'D'], desc: '切换密度' },
  { keys: ['⌘', '↵'], desc: '发送或执行当前输入' },
  { keys: ['Esc'], desc: '关闭浮层或停止等待' },
]

useFocusTrap({
  active: () => ui.shortcutsOpen,
  container: panelEl,
  onEscape: () => ui.closeShortcuts(),
  initialFocus: () => closeBtn.value,
})
</script>

<template>
  <Teleport to="body">
    <div v-if="ui.shortcutsOpen" class="sc" role="presentation">
      <div class="sc__scrim" aria-hidden="true" @click="ui.closeShortcuts()" />
      <div ref="panelEl" class="sc__panel" role="dialog" aria-modal="true" aria-label="快捷键">
        <header class="sc__head">
          <h2 class="sc__title">键盘快捷键</h2>
          <button
            ref="closeBtn"
            type="button"
            class="sc__close"
            aria-label="关闭"
            @click="ui.closeShortcuts()"
          >
            ✕
          </button>
        </header>
        <div class="sc__body" role="region" aria-label="快捷键列表" tabindex="0">
          <p class="sc__hint">⌘ 也可用 Ctrl，⇧ 表示 Shift。</p>
          <dl class="sc__list">
            <div v-for="(s, i) in SHORTCUTS" :key="i" class="sc__item">
              <dt class="sc__keys">
                <kbd v-for="(k, j) in s.keys" :key="j">{{ k }}</kbd>
              </dt>
              <dd class="sc__desc">{{ s.desc }}</dd>
            </div>
          </dl>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.sc {
  position: fixed;
  inset: 0;
  z-index: var(--z-cmdk);
  display: flex;
  align-items: flex-start;
  justify-content: center;
  /* dvh 防移动地址栏跳动；手机档顶距收窄 */
  padding: 10dvh var(--space-4) var(--space-4);
}
@media (max-width: 640px) {
  .sc {
    padding-top: var(--space-4);
  }
}
.sc__scrim {
  position: absolute;
  inset: 0;
  background: rgba(2, 6, 23, 0.5);
}
.sc__panel {
  position: relative;
  width: 100%;
  max-width: var(--shortcuts-w);
  max-height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--glass-bg-strong);
  -webkit-backdrop-filter: blur(var(--glass-blur-strong)) saturate(1.4);
  backdrop-filter: blur(var(--glass-blur-strong)) saturate(1.4);
  border: 1px solid var(--glass-border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lg);
  overflow: hidden;
  animation: cmdk-in var(--dur-base) var(--ease-out);
}
@keyframes cmdk-in {
  from {
    opacity: 0;
    transform: translateY(calc(-1 * var(--space-2))) scale(0.98);
  }
  to {
    opacity: 1;
    transform: translateY(0) scale(1);
  }
}
.sc__head {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: var(--space-3) var(--space-4);
  border-bottom: 1px solid var(--glass-border);
}
.sc__title {
  font-size: var(--fs-md);
  font-weight: var(--fw-bold);
}
.sc__close {
  width: var(--control-h-sm);
  height: var(--control-h-sm);
  color: var(--text-muted);
  background: transparent;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
}
.sc__close:hover {
  color: var(--text);
  background: var(--surface-2);
}
.sc__body {
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: var(--space-3) var(--space-4) var(--space-4);
}
.sc__body:focus-visible {
  outline-offset: calc(-1 * var(--ring-w));
}
.sc__hint {
  color: var(--text-muted);
  font-size: var(--fs-xs);
  margin: 0 0 var(--space-2);
}
.sc__list {
  margin: 0;
}
.sc__item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  padding: var(--row-py) 0;
  border-bottom: 1px solid var(--glass-border);
}
.sc__item:last-child {
  border-bottom: none;
}
.sc__keys {
  display: inline-flex;
  gap: var(--space-1);
  margin: 0;
  flex-shrink: 0;
}
.sc__desc {
  margin: 0;
  color: var(--text-muted);
  font-size: var(--fs-sm);
  text-align: right;
}
</style>
