<script setup lang="ts">
import { computed, reactive, watch } from 'vue'
import NavModuleIcon from './navigation/NavModuleIcon.vue'
import { RouterLink, useRoute } from 'vue-router'
const groups = [
  {
    name: '业务中心',
    icon: 'review',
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
    name: 'AI 应用',
    icon: 'agent',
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
    icon: 'rag',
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
    name: '运营分析',
    icon: 'pulse',
    items: [
      ['运营与审计', '/work/operations'],
      ['用量与费用', '/work/usage'],
    ],
  },
  { name: '组织管理', icon: 'workflow', items: [['账号与权限', '/work/access']] },
  {
    name: '系统管理',
    icon: 'channel',
    items: [
      ['接入与运行检查', '/work/readiness'],
      ['模型路由', '/work/models'],
      ['插件市场', '/work/plugins'],
      ['渠道管理', '/m/channel'],
    ],
  },
]
defineEmits<{ navigate: []; clear: [] }>()
const props = defineProps<{ query: string }>()
const route = useRoute()
const open = reactive(new Set(['业务中心']))
watch(
  () => route.path,
  (path) => {
    const active = groups.find((g) => g.items.some(([, to]) => to === path))
    if (active) open.add(active.name)
  },
  { immediate: true },
)
const term = computed(() => props.query.trim().toLowerCase())
const matches = computed(() =>
  groups
    .map((g) => ({
      ...g,
      items: g.items.filter(([label]) => (g.name + label).toLowerCase().includes(term.value)),
    }))
    .filter((g) => g.items.length),
)
function toggle(name: string) {
  if (open.has(name)) open.delete(name)
  else open.add(name)
}
</script>
<template>
  <p v-if="!matches.length" role="status">
    未找到业务菜单 <button class="link" @click="$emit('clear')">清除搜索</button>
  </p>
  <section v-for="group in matches" :key="group.name">
    <h2>
      <button :disabled="!!term" :aria-expanded="!!term || open.has(group.name)" @click="toggle(group.name)">
        <NavModuleIcon :name="group.icon" />{{ group.name }}<span aria-hidden="true">›</span>
      </button>
    </h2>
    <div v-show="term || open.has(group.name)">
      <RouterLink v-for="[label, path] in group.items" :key="path" :to="path" @click="$emit('navigate')">{{
        label
      }}</RouterLink>
    </div>
  </section>
</template>
<style scoped>
section {
  margin: 6px 0;
}
h2 {
  margin: 0;
}
h2 button {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 11px 14px;
  border: 0;
  background: transparent;
  color: var(--text);
  font-family: inherit;
  font-weight: 600;
  font-size: 14px;
  cursor: pointer;
  border-radius: 8px;
}
h2 button:disabled {
  cursor: default;
}
h2 button:enabled:hover {
  background: var(--surface-2);
}
h2 span {
  margin-left: auto;
  font-size: 18px;
  line-height: 1;
  color: var(--text-muted);
}
h2 [aria-expanded='true'] span {
  transform: rotate(90deg);
}
p {
  font-size: 14px;
  padding: 12px;
}
a {
  display: flex;
  gap: 12px;
  align-items: center;
  color: var(--text);
  text-decoration: none;
  padding: 8px 4px 8px 31px;
  font-size: 14px;
  border-radius: 8px;
}
a::before {
  content: '';
  width: 6px;
  height: 6px;
  border-radius: 50%;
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
