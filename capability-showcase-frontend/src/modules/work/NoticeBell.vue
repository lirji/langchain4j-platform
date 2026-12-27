<script setup lang="ts">
import { RouterLink, useRoute } from 'vue-router'
import { computed, ref, onMounted, onUnmounted, watch } from 'vue'
import { useFeed } from './feed'
import Icon from '../../components/layout/navigation/NavModuleIcon.vue'
const { remaining, busy, error, data, readKnown, load, saving, attention, action } = useFeed()
const route = useRoute()
const opened = ref(false)
const el = ref<HTMLElement>()
const trigger = ref<HTMLButtonElement>()
const count = computed(() => (remaining.value.length > 99 ? '99+' : String(remaining.value.length)))
const label = computed(() => {
  if (busy.value) return '通知中心，正在读取'
  if (error.value || !data.value) return '通知中心'
  if (data.value.unavailable) return '通知中心，通知来源暂不可用'
  if (!readKnown.value) return '通知中心，已读状态未知'
  if (data.value.issues.length) return '通知中心，部分来源不可用，已加载 ' + count.value + ' 条未读'
  return '通知中心，' + count.value + ' 条未读'
})
const preview = computed(() => remaining.value.slice(0, 5))
function outside(e: Event) {
  if (!el.value?.contains(e.target as Node)) opened.value = false
}
function close() {
  opened.value = false
  trigger.value?.focus()
}
watch(
  () => route.fullPath,
  () => {
    opened.value = false
  },
)
onMounted(() => {
  document.addEventListener('click', outside)
  document.addEventListener('focusin', outside)
})
onUnmounted(() => {
  document.removeEventListener('click', outside)
  document.removeEventListener('focusin', outside)
})
</script>
<template>
  <div ref="el" class="bell" @keydown.esc.stop="close">
    <button
      ref="trigger"
      type="button"
      :aria-label="label"
      :aria-expanded="opened"
      :aria-controls="opened ? 'notice-preview' : undefined"
      @click="opened = !opened"
    >
      <Icon name="bell" /><b v-if="remaining.length" aria-hidden="true">{{ count }}</b>
    </button>
    <section v-if="opened" id="notice-preview" class="work pop" aria-label="未读通知">
      <div class="line top">
        <h2>
          未读通知<template v-if="readKnown && !data?.issues.length"> · {{ remaining.length }}</template>
        </h2>
        <button type="button" class="link" :disabled="busy || saving" @click="load">刷新</button>
        <button type="button" class="link" aria-label="关闭通知预览" @click="close">关闭</button>
      </div>
      <div class="content">
        <p v-if="busy" role="status">{{ data ? '正在更新，暂时显示上次结果' : '正在读取通知…' }}</p>
        <p v-else-if="error" role="alert">通知读取失败，请刷新重试。</p>
        <p v-else-if="data?.unavailable" role="alert">通知来源暂不可用，请刷新重试。</p>
        <p v-else-if="!readKnown" role="status">暂时无法获取已读状态。可刷新重试，或打开全部通知查看。</p>
        <p v-else-if="data?.issues.length" role="status">部分来源不可用。已加载 {{ remaining.length }} 条未读，刷新后可重新核对。</p>
        <p v-else-if="!remaining.length" class="muted">暂无未读通知</p>
        <RouterLink v-for="n in preview" :key="n.id" class="notice-link" :to="n.link" @click="close">
          <span class="line">
            <strong>{{ n.title }}</strong>
            <small :class="{ attention: attention(n.id) }">{{ action(n.id) }} →</small>
          </span>
          <span class="excerpt">{{ n.summary }}</span>
        </RouterLink>
      </div>
      <RouterLink class="all" to="/work/notifications" @click="close">查看全部通知 →</RouterLink>
    </section>
  </div>
</template>
<style scoped>
.bell {
  position: relative;
}
.bell > button {
  display: grid;
  place-items: center;
  width: var(--unit-36);
  height: var(--unit-36);
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  cursor: pointer;
}
.bell > button[aria-expanded='true'] {
  background: var(--primary-soft);
  color: var(--primary);
  border-color: var(--primary);
}
b {
  position: absolute;
  right: calc(-1 * var(--space-1));
  top: calc(-1 * var(--unit-6));
  background: var(--danger);
  color: var(--surface);
  border-radius: var(--radius-pill);
  font-size: var(--fs-xs);
  min-width: var(--space-4);
  padding: 0 var(--space-1);
  line-height: 1.4;
}
.work.pop {
  position: absolute;
  top: calc(100% + var(--space-3));
  right: calc(-1 * var(--space-8));
  /* 覆盖工作区相对父元素的宽度上限，触发按钮本身仅有一个图标宽。 */
  max-width: calc(100vw - var(--space-4));
  width: calc(var(--card-min) + var(--unit-40));
  margin: 0;
  padding: 0;
  display: grid;
  grid-template-rows: auto minmax(0, 1fr) auto;
  max-height: calc(100dvh - var(--header-h) - var(--space-5));
  background: var(--surface);
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-lg);
  z-index: var(--z-popover);
  white-space: normal;
  text-align: start;
}
.top,
.all,
.content p,
.notice-link {
  padding: var(--space-3) var(--space-4);
}
.top {
  border-bottom: 1px solid var(--border);
}
.top .link {
  min-height: var(--unit-36);
}
.top h2 {
  margin-inline-end: auto;
}
.content {
  overflow: auto;
  overscroll-behavior: contain;
}
.notice-link {
  display: grid;
  gap: var(--space-1);
}
.notice-link + .notice-link,
.all {
  border-top: 1px solid var(--border);
}
.work .notice-link {
  color: var(--text);
}
.work .notice-link:hover,
.notice-link:focus-visible {
  background: var(--surface-2);
  text-decoration: none;
}
.notice-link:focus-visible {
  outline-offset: calc(-1 * var(--ring-w));
}
.notice-link .line {
  gap: var(--space-1) var(--space-2);
}
.notice-link .attention {
  color: var(--primary);
}
.excerpt {
  font-size: var(--fs-sm);
  color: var(--text-muted);
  font-weight: 400;
  overflow-wrap: anywhere;
}
.all {
  text-align: center;
}
@media (max-width: 640px) {
  .work.pop {
    position: fixed;
    top: calc(var(--header-h) + var(--space-1));
    right: var(--space-2);
    width: calc(100% - var(--space-4));
  }
}
</style>
