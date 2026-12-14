<script setup lang="ts">
import { computed, type Component } from 'vue'
import GenericModuleView from './GenericModuleView.vue'
import ChatConsoleView from './chat/ChatConsoleView.vue'
import AsyncMonitorView from './tasks/AsyncMonitorView.vue'
import WorkflowDeskView from './workflow/WorkflowDeskView.vue'
import MultimodalConsoleView from './multimodal/MultimodalConsoleView.vue'
import InteropEvalView from './interop/InteropEvalView.vue'
import ChannelConsoleView from './channel/ChannelConsoleView.vue'
import RagWorkspaceView from './rag/RagWorkspaceView.vue'
import AgentLabView from './agent/AgentLabView.vue'
import AnalyticsLabView from './analytics/AnalyticsLabView.vue'

import { useRoute } from 'vue-router'
const route = useRoute()
const taskId = computed(() => {
  const id = route.query.taskId
  return (props.capId === 'agent.tasks.stream' || props.capId === 'async.stream') && typeof id === 'string' && /^[A-Za-z0-9._:-]{1,180}$/.test(id) ? id : undefined
})
const props = defineProps<{ moduleId: string; capId?: string }>()

// 有状态 / 领域专用视图；其余走数据驱动的 GenericModuleView。
const SPECIALIZED: Record<string, Component> = {
  chat: ChatConsoleView,
  rag: RagWorkspaceView,
  agent: AgentLabView,
  tasks: AsyncMonitorView,
  analytics: AnalyticsLabView,
  workflow: WorkflowDeskView,
  multimodal: MultimodalConsoleView,
  'interop-eval': InteropEvalView,
  channel: ChannelConsoleView,
}

const view = computed<Component>(() => SPECIALIZED[props.moduleId] ?? GenericModuleView)
</script>

<template>
  <component :is="view" :key="JSON.stringify([moduleId, taskId])" v-bind="taskId ? { taskId } : {}"  :module-id="moduleId" :cap-id="capId" />
</template>
