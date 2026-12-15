<script setup lang="ts">
import { RouterLink } from 'vue-router'
import { ref, onMounted, onUnmounted } from 'vue'
import { useFeed } from './feed'
import Icon from '../../components/layout/navigation/NavModuleIcon.vue'
const { remaining, busy, error, data, load } = useFeed()
const opened = ref(false),
  el = ref<HTMLElement>(),
  trigger = ref<HTMLButtonElement>()
function outside(e: Event) {
  if (!el.value?.contains(e.target as Node)) opened.value = false
}
function close() {
  opened.value = false
  trigger.value?.focus()
}
onMounted(() => document.addEventListener('click', outside))
onUnmounted(() => document.removeEventListener('click', outside))
</script>
<template>
  <div ref="el" class="bell" @keydown.esc.stop="close">
    <button
      ref="trigger"
      type="button"
      aria-label="通知中心"
      :aria-expanded="opened"
      @click="opened = !opened"
    >
      <Icon name="bell" /><b v-if="remaining.length">{{
        remaining.length > 99 ? '99+' : remaining.length
      }}</b>
    </button>
    <div v-if="opened" class="work box stack pop">
      <div class="line">
        <h2>未读通知 · {{ remaining.length }}</h2>
        <button class="link" :disabled="busy" @click="load">刷新</button>
      </div>
      <p v-if="busy">正在读取…</p>
      <p v-else-if="error || data?.issues.length">部分通知不可用，请在通知中心核对</p>
      <p v-else-if="!remaining.length" class="muted">暂无未读通知</p>
      <RouterLink v-for="n in remaining.slice(0, 5)" :key="n.id" class="divider" :to="n.link" @click="close"
        >{{ n.title }}
        <p class="muted">{{ n.summary }}</p></RouterLink
      >
      <RouterLink to="/work/notifications" @click="close">查看全部通知 →</RouterLink>
    </div>
  </div>
</template>
<style scoped>
.bell {
  position: relative;
}
.bell > button {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: 8px;
  cursor: pointer;
}
b {
  position: absolute;
  right: -4px;
  top: -6px;
  background: var(--danger);
  color: white;
  border-radius: 14px;
  font-size: 11px;
  min-width: 16px;
  padding: 1px 3px;
}
.work.pop {
  position: absolute;
  top: 28px;
  right: -66px;
  width: 340px;
  box-shadow: 0 12px 40px #10244422;
  max-height: 75dvh;
  overflow: auto;
}
@media (max-width: 800px) {
  .work.pop {
    position: fixed;
    top: 42px;
    right: 8px;
    width: min(340px, 95vw);
  }
}
</style>
