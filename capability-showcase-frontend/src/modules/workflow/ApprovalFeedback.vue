<script setup lang="ts">
import { ref } from 'vue'
import { RouterLink } from 'vue-router'
import InfoNote from '../_shared/InfoNote.vue'
import { recordLink } from '../work/flowHistory'
import { scrollIntoMain } from '../../utils/scroll'

defineProps<{
  warning: string
  note: string | null
  info: boolean
  error: string | null
  receipt: string
  resume: number | null
  verify: boolean
  busy: boolean
}>()
defineEmits<{ verify: [] }>()
const panel = ref<HTMLElement>()

function reveal() {
  const el = panel.value
  // 操作按钮在提交中禁用，焦点可能回到 body。若用户已转到其他控件，保持当前位置。
  if (!el || document.activeElement !== document.body) return
  const target = el.querySelector<HTMLElement>('button:enabled, a[href]') ?? el
  target.focus({ preventScroll: true })
  const frame = el.closest('main')?.getBoundingClientRect()
  const box = el.getBoundingClientRect()
  if (box.top < (frame?.top ?? 0) || box.bottom > (frame?.bottom ?? innerHeight)) {
    scrollIntoMain(el, { behavior: 'auto' })
  }
}
defineExpose({ reveal })
</script>

<template>
  <div ref="panel" class="approval-feedback" tabindex="-1" role="group" aria-label="办理反馈">
    <InfoNote v-if="warning" tone="warning" role="status">{{ warning }}</InfoNote>
    <InfoNote v-if="note" :tone="info ? 'info' : 'success'" role="status">
      {{ note }}
      <RouterLink v-if="receipt" :to="recordLink(receipt, true)">查看办理记录 →</RouterLink>
    </InfoNote>
    <InfoNote v-if="error" tone="danger" role="alert">
      {{ error }}
      <span v-if="resume && resume > 1">已保留第 {{ resume }} 页的位置，重试后会按最新待办重新定位。</span>
    </InfoNote>
    <button v-if="verify" class="btn btn--ghost" type="button" :disabled="busy" @click="$emit('verify')">
      重新核对待办
    </button>
  </div>
</template>

<style scoped>
.approval-feedback {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-2);
  overflow-wrap: anywhere;
}
.approval-feedback button {
  justify-self: start;
}
</style>
