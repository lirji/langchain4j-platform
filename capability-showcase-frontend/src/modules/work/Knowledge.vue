<script setup lang="ts">
import KnowledgeSyncPanel from '../rag/KnowledgeSyncPanel.vue'
import KnowledgeOperationsPanel from '../rag/KnowledgeOperationsPanel.vue'
import RetrievalQualityPanel from '../rag/RetrievalQualityPanel.vue'
defineProps<{ panel: string }>()
</script>
<template>
  <div class="work">
    <nav class="row" aria-label="知识运营">
      <RouterLink to="/m/rag/rag.documents.list">文档管理</RouterLink>
      <RouterLink to="/work/sources">数据源同步</RouterLink>
      <RouterLink to="/work/review">知识审核与发布</RouterLink>
      <RouterLink to="/work/quality">质量评测</RouterLink>
    </nav>
    <div class="stack">
      <KnowledgeSyncPanel v-if="panel === 'sources'" />
      <KnowledgeOperationsPanel v-else-if="panel === 'review'" />
      <RetrievalQualityPanel v-else />
    </div>
  </div>
</template>
