<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import KnowledgeSyncPanel from '../rag/KnowledgeSyncPanel.vue'
import KnowledgeOperationsPanel from '../rag/KnowledgeOperationsPanel.vue'
import RetrievalQualityPanel from '../rag/RetrievalQualityPanel.vue'
import { useWorkspacePermissions } from './permissions'
const { can } = useWorkspacePermissions()
defineProps<{ panel: string }>()
</script>
<template>
  <div class="work">
    <PageHeading icon="rag" :title="panel === 'sources' ? '数据源同步' : panel === 'review' ? '知识审核与发布' : '质量评测'" :hint="panel === 'sources' ? '管理采集来源并检查同步结果。' : panel === 'review' ? '核对文档差异，再决定发布或回滚。' : '用评测样本检验知识检索效果。'">
      <RouterLink v-if="can('ingest')" class="btn btn--primary" to="/m/rag/rag.upload.file">上传文档</RouterLink>
    </PageHeading>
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
