<script setup lang="ts">
/**
 * 领域工作台的「分区」容器——标题 + 说明 + 可选 notice 槽 + 内容槽。
 * 仅负责布局；专用视图用它把相关能力组织成语义分区。
 *
 * collapsible=true 时标题变为可折叠开关（内容 v-show，不销毁 DOM，保留内部组件状态）。
 */
import { computed, ref, useId, watch } from 'vue'
import { useModuleDirectory } from './moduleDirectory'

const props = withDefaults(
  defineProps<{
    title: string
    subtitle?: string
    outcome?: unknown
    collapsible?: boolean
    defaultOpen?: boolean
    /** 外部强制展开（侧栏深链聚焦）；变回 false 不自动收起，避免打断用户已打开的分区。 */
    opened?: boolean
  }>(),
  { collapsible: false, defaultOpen: true },
)

const bodyId = useId()
const open = ref(props.defaultOpen || !!props.opened)
const directory = useModuleDirectory()
const section = ref<HTMLElement>()
const body = ref<HTMLElement>()
const canCollapse = computed(() => props.collapsible || !!directory)
directory?.register(props.title, section, () => { open.value = true })
directory?.track(body, () => props.outcome)
watch(
  () => props.opened,
  (v) => {
    if (v) open.value = true
  },
)
function toggle(): void {
  if (canCollapse.value) open.value = !open.value
}
</script>

<template>
  <section ref="section" class="wb-sec" :aria-label="title" :tabindex="directory ? -1 : undefined"
    :class="{ 'wb-sec--collapsed': canCollapse && !open }">
    <header class="wb-sec__head">
      <button
        v-if="canCollapse"
        type="button"
        class="wb-sec__toggle"
        :aria-expanded="open"
        :aria-controls="bodyId"
        @click="toggle"
      >
        <span class="wb-sec__chevron" :class="{ 'is-open': open }" aria-hidden="true">▸</span>
        <span class="wb-sec__heading">
          <span class="wb-sec__title">{{ title }}</span>
        </span>
      </button>
      <div v-else class="wb-sec__heading">
        <h2 class="wb-sec__title">{{ title }}</h2>
        <p v-if="subtitle" class="wb-sec__sub">{{ subtitle }}</p>
      </div>
      <div v-if="$slots.actions || directory" class="wb-sec__actions">
        <div v-if="$slots.actions" v-show="open"><slot name="actions" /></div>
        <button v-if="directory" type="button" class="btn btn--ghost btn--sm" @click="directory.back">返回目录</button>
      </div>
    </header>
    <p v-if="canCollapse && subtitle" v-show="open" class="wb-sec__sub">{{ subtitle }}</p>
    <div v-if="$slots.notice" v-show="open" class="wb-sec__notice"><slot name="notice" /></div>
    <div :id="bodyId" ref="body" v-show="open" :tabindex="directory ? -1 : undefined" class="wb-sec__body"><slot /></div>
  </section>
</template>

<style scoped>
.wb-sec {
  position: relative;
  padding: var(--space-5) 0;
}
/* 分区分隔：渐变发丝线（左浓右淡） */
.wb-sec::before {
  content: '';
  position: absolute;
  top: 0;
  left: 0;
  right: 0;
  height: var(--hairline);
  background: linear-gradient(90deg, var(--border), transparent 70%);
}
.wb-sec:first-child {
  padding-top: var(--space-3);
}
.wb-sec:first-child::before {
  display: none;
}
.wb-sec__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-3);
  flex-wrap: wrap;
}
/* 折叠开关：整块标题可点，视觉与静态标题一致 */
.wb-sec__toggle {
  display: flex;
  align-items: flex-start;
  gap: var(--space-2);
  padding: 0;
  background: none;
  border: none;
  text-align: left;
  cursor: pointer;
  color: inherit;
}
.wb-sec__chevron {
  margin-top: var(--unit-2);
  color: var(--text-subtle);
  transition: transform var(--dur) var(--ease);
}
.wb-sec__chevron.is-open {
  transform: rotate(90deg);
}
.wb-sec__title {
  font-size: var(--fs-lg);
  font-weight: 700;
}
.wb-sec__sub {
  display: block;
  margin-top: var(--space-1);
  font-size: var(--fs-sm);
  color: var(--text-muted);
  max-width: 82ch;
  line-height: 1.55;
}
.wb-sec__actions, .wb-sec__actions > div {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
}
.wb-sec__notice {
  margin-top: var(--space-3);
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}
.wb-sec__body {
  margin-top: var(--space-4);
}
@media (prefers-reduced-motion: reduce) {
  .wb-sec__chevron {
    transition: none;
  }
}
</style>
