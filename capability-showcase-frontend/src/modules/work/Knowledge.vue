<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import KnowledgeNavigation from '../rag/KnowledgeNavigation.vue'
import KnowledgeSyncPanel from '../rag/KnowledgeSyncPanel.vue'
import KnowledgeOperationsPanel from '../rag/KnowledgeOperationsPanel.vue'
import RetrievalQualityPanel from '../rag/RetrievalQualityPanel.vue'
defineProps<{ panel: string }>()
</script>
<template>
  <div class="work">
    <PageHeading icon="rag" :title="panel === 'sources' ? '数据源同步' : panel === 'review' ? '知识审核与发布' : '质量评测'" :hint="panel === 'sources' ? '管理采集来源并检查同步结果。' : panel === 'review' ? '核对文档差异，再决定发布或回滚。' : '用评测样本检验知识检索效果。'" />
    <KnowledgeNavigation />
    <div class="stack">
      <KnowledgeSyncPanel v-if="panel === 'sources'" />
      <KnowledgeOperationsPanel v-else-if="panel === 'review'" />
      <RetrievalQualityPanel v-else />
    </div>
  </div>
</template>
