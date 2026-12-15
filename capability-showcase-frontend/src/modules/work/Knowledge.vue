<script setup lang="ts">
import KnowledgeSyncPanel from '../rag/KnowledgeSyncPanel.vue'
import KnowledgeOperationsPanel from '../rag/KnowledgeOperationsPanel.vue'
import RetrievalQualityPanel from '../rag/RetrievalQualityPanel.vue'
defineProps<{ panel: string }>()
</script>
<template>
  <div class="work">
    <header class="line">
      <h1>{{ panel === 'sources' ? '数据源同步' : panel === 'review' ? '知识审核与发布' : '质量评测' }}</h1>
      <RouterLink class="btn btn--primary" to="/m/rag/rag.upload.file">上传文档</RouterLink>
    </header>
    <nav class="work-tabs" aria-label="知识运营">
      <RouterLink to="/m/rag/rag.documents.list">文档管理</RouterLink>
      <RouterLink to="/m/rag/rag.ingestions.get">入库任务</RouterLink
      ><RouterLink to="/work/libraries">集合管理</RouterLink
      ><RouterLink to="/work/sources">数据源同步</RouterLink>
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
