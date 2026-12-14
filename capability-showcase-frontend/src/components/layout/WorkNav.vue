<script setup lang="ts">
import { RouterLink } from 'vue-router'
const groups = [
  {
    name: 'AI 应用',
    items: [
      ['应用发布', '/work/applications'],
      ['Prompt 中心', '/work/prompts'],
      ['智能体配置', '/work/studio'],
      ['智能对话', '/m/chat'],
      ['我的智能体', '/work/agents'],
      ['智能体调试', '/m/agent'],
      ['数据问答', '/m/analytics'],
      ['多模态助手', '/m/multimodal'],
      ['记忆管理', '/memories'],
    ],
  },
  {
    name: '知识中心',
    items: [
      ['知识库管理', '/work/libraries'],
      ['文档管理', '/m/rag/rag.documents.list'],
      ['上传文档', '/m/rag/rag.upload.file'],
      ['入库任务', '/m/rag/rag.ingestions.get'],
      ['数据源同步', '/work/sources'],
      ['知识审核与发布', '/work/review'],
      ['知识检索', '/m/rag/rag.query'],
      ['质量评测', '/work/quality'],
    ],
  },
  {
    name: '业务中心',
    items: [
      ['通知中心', '/work/notifications'],
      ['流程记录', '/work/history'],
      ['我的任务', '/work/tasks'],
      ['审批待办', '/work/approvals'],
      ['发起退款', '/m/workflow/workflow.refund.start'],
      ['流程查询', '/m/workflow/workflow.instances.get'],
    ],
  },
  {
    name: '运营与管理',
    items: [
      ['接入与运行检查', '/work/readiness'],
      ['插件市场', '/work/plugins'],
      ['运营与审计', '/work/operations'],
      ['模型路由', '/work/models'],
      ['用量与费用', '/work/usage'],
      ['账号与权限', '/work/access'],
      ['渠道管理', '/m/channel'],
    ],
  },
]
defineEmits<{ navigate: [] }>()
</script>
<template>
  <section v-for="group in groups" :key="group.name">
    <h2>{{ group.name }}</h2>
    <RouterLink v-for="[label, path] in group.items" :key="path" :to="path" @click="$emit('navigate')">{{
      label
    }}</RouterLink>
  </section>
</template>
<style scoped>
section {
  margin: 12px 0;
}
h2 {
  font-size: 12px;
  letter-spacing: 0.07em;
  color: var(--text-muted);
  padding: 6px 14px;
  margin: 0;
  font-weight: 600;
}
a {
  display: flex;
  gap: 12px;
  align-items: center;
  color: var(--text);
  text-decoration: none;
  padding: 8px 16px;
  font-size: 14px;
  border-radius: 8px;
}
a::before {
  content: '';
  width: 6px;
  height: 6px;
  border-radius: 2px;
  border: 1px solid var(--text-subtle);
}
a:hover {
  background: var(--surface-2);
}
a.router-link-exact-active {
  color: var(--primary);
  background: var(--primary-soft);
  font-weight: 600;
}
a.router-link-exact-active::before {
  background: currentColor;
  border-color: currentColor;
}
</style>
