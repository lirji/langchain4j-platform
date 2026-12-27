<script setup lang="ts">
// 每种能力使用独立的运行器，切换后保留输入、附件、响应和执行门禁。
import { moveSelection } from '../../utils/selectionKeys'
import { computed, reactive, ref, watch } from 'vue'
import { useCatalogStore } from '../../stores/catalog'
import { isStreamingKind } from '../../api/client'
import type { Capability } from '../../types/catalog'
import CapabilityRunner from '../../components/capability/CapabilityRunner.vue'
import EmptyState from '../../components/common/EmptyState.vue'
import ModuleHeader from '../../components/layout/ModuleHeader.vue'
import WorkbenchSection from '../_shared/WorkbenchSection.vue'
import InfoNote from '../_shared/InfoNote.vue'

const props = defineProps<{ moduleId: string; capId?: string }>()
const catalog = useCatalogStore()

const module = computed(() => catalog.moduleById(props.moduleId))
const focusedCap = computed(() =>
  props.capId ? (module.value?.capabilities ?? []).find((c) => c.id === props.capId) : undefined,
)

const IMAGE_IDS = [
  'vision.caption.file',
  'vision.caption.json',
  'chat.vision',
  'rag.image.ingest',
  'rag.image.search',
]
const VOICE_IDS = ['voice.transcribe', 'voice.chat', 'voice.chat.stream']

function pick(ids: string[]): Capability[] {
  return ids.map((id) => catalog.capabilityById(id)).filter((c): c is Capability => !!c)
}
const groups = computed(() => [
  { id: 'image', title: '图像', caps: pick(IMAGE_IDS) },
  { id: 'voice', title: '语音', caps: pick(VOICE_IDS) },
].filter(group => group.caps.length))
const activeGroup = ref('')
const selected = reactive<Record<string, string>>({})
const running = ref(false)
const workspace = ref<HTMLElement>()
watch(groups, (groups) => {
  if (!groups.some(group => group.id === activeGroup.value)) activeGroup.value = groups[0]?.id ?? ''
  for (const group of groups) {
    if (!group.caps.some(c => c.id === selected[group.id])) selected[group.id] = group.caps[0].id
  }
}, { immediate: true })

function choose(group: string, id?: string) {
  if (running.value) return
  if (group !== activeGroup.value || (id && id !== selected[group])) {
    // 离开播放器时暂停预览。附件仍保留在本页，卸载时由 FileField 释放对象 URL。
    workspace.value?.querySelectorAll('audio').forEach(audio => { if (!audio.paused) audio.pause() })
  }
  activeGroup.value = group
  if (id) selected[group] = id
}

// 深链聚焦语音流式能力时，额外提示 multipart-sse 语义。
const focusedIsStream = computed(
  () => !!focusedCap.value && isStreamingKind(focusedCap.value.requestKind),
)
</script>

<template>
  <EmptyState
    v-if="!module"
    variant="error"
    title="模块不存在"
    :description="`未找到模块「${moduleId}」。`"
  />

  <!-- 深链：单能力聚焦（通用运行器；multipart-sse 自动走流式控制台） -->
  <template v-else-if="capId && focusedCap">
    <div class="mm mm--focus">
      <InfoNote v-if="focusedIsStream" tone="info" class="mm__focus-note">
        该能力为 <strong>multipart-sse</strong>（文件上传 + SSE 流式响应），执行后逐句返回。
      </InfoNote>
      <CapabilityRunner :key="focusedCap.id" :cap="focusedCap" />
    </div>
  </template>

  <EmptyState
    v-else-if="capId && !focusedCap"
    variant="error"
    title="能力不存在"
    :description="`模块「${module.title}」下未找到能力「${capId}」。`"
  />

  <div v-else ref="workspace" class="mm">
    <ModuleHeader :module-id="moduleId" task-title="多模态助手">
      <template #details>
        <InfoNote tone="info" class="mm__banner">
          本地默认使用百炼提供图像与语音能力。语音通过文件上传，不采集麦克风。
          图片入库需要 <code>ingest</code> 权限。
        </InfoNote>
      </template>
    </ModuleHeader>
    <div v-if="groups.length" class="mm__groups" role="group" aria-label="输入类型" @keydown="moveSelection">
      <button v-for="group in groups" :key="group.id" type="button" :disabled="running"
        class="btn" :class="group.id === activeGroup ? 'btn--primary' : 'btn--ghost'"
        :aria-pressed="group.id === activeGroup" :tabindex="group.id === activeGroup ? 0 : -1"
        @click="choose(group.id)">{{ group.title }}</button>
    </div>
    <small v-if="groups.length" role="status">
      {{ running ? '正在处理。完成或停止后可切换。' : '在本页切换可保留各项输入、附件和结果。刷新或离开后需重新选择文件。' }}
    </small>

    <WorkbenchSection v-for="group in groups" :key="group.id" v-show="group.id === activeGroup"
      :title="group.title + '处理'">
      <div class="mm__selector" role="tablist" :aria-label="group.title + '能力'" @keydown="moveSelection">
        <button
          v-for="c in group.caps"
          :id="'media-' + c.id"
          :key="c.id"
          type="button"
          role="tab"
          class="mm__opt"
          :data-cap="c.id"
          :data-active="c.id === selected[group.id]"
          :aria-selected="c.id === selected[group.id]"
          :aria-controls="'media-panel-' + group.id"
          :tabindex="c.id === selected[group.id] ? 0 : -1"
          :disabled="running"
          :title="c.state === 'flag-off' ? '未启用，需开启 ' + c.featureFlag : c.description"
          @click="choose(group.id, c.id)"
        >
          {{ c.title }}
          <span v-if="isStreamingKind(c.requestKind)" class="mm__opt-badge">SSE</span>
          <span v-if="c.state === 'flag-off'" class="mm__opt-flag">未启用</span>
        </button>
      </div>
      <div :id="'media-panel-' + group.id" role="tabpanel" :aria-labelledby="'media-' + selected[group.id]">
        <KeepAlive :max="group.caps.length">
          <CapabilityRunner :key="selected[group.id]" :cap="catalog.capabilityById(selected[group.id])!"
            compact @busy="running = $event" />
        </KeepAlive>
      </div>
    </WorkbenchSection>

    <EmptyState
      v-if="!groups.length"
      variant="empty"
      icon="⏳"
      title="能力待补"
      description="未在目录中找到多模态能力。"
    />
  </div>
</template>

<style scoped>
.mm {
  max-width: var(--content-max);
  margin: 0 auto;
  padding: var(--space-6) var(--space-5);
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}
.mm--focus {
  max-width: none;
  padding: 0;
}
.mm__focus-note {
  margin: var(--space-4) var(--space-5) 0;
}
.mm__groups {
  max-width: var(--form-max);
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
.mm__groups button {
  flex: 1;
}
.mm__banner {
  margin: 0;
}

/* 能力选择器 chips */
.mm__selector {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  margin-bottom: var(--space-4);
}
.mm__opt {
  display: inline-flex;
  align-items: center;
  gap: var(--unit-6);
  font-size: var(--fs-sm);
  font-weight: var(--fw-semibold);
  padding: var(--unit-6) var(--space-3);
  color: var(--text-muted);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-pill);
  transition: color var(--dur) var(--ease), background var(--dur) var(--ease),
    border-color var(--dur) var(--ease);
}
.mm__opt:hover {
  color: var(--text);
  background: var(--surface-2);
}
.mm__opt:focus-visible {
  outline: none;
  box-shadow: 0 0 0 3px var(--primary-border);
}
.mm__opt[data-active='true'] {
  color: var(--primary);
  background: var(--primary-soft);
  border-color: var(--primary-border);
}
.mm__opt-badge {
  font-size: var(--fs-xs);
  font-weight: var(--fw-bold);
  padding: 0 var(--unit-6);
  border-radius: var(--radius-sm);
  color: var(--stream);
  background: var(--stream-soft);
  border: 1px solid var(--stream-border);
}
.mm__opt-flag {
  font-size: var(--fs-xs);
  font-weight: var(--fw-bold);
  padding: 0 var(--unit-6);
  border-radius: var(--radius-sm);
  color: var(--neutral);
  background: var(--neutral-soft);
  border: 1px solid var(--neutral-border);
}
</style>
