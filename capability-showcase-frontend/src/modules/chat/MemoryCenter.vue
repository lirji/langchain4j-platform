<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { useRoute } from 'vue-router'
import MemoryGovernancePanel from './MemoryGovernancePanel.vue'
const route = useRoute()
</script>
<template>
  <div class="center">
    <PageHeading icon="chat" title="记忆管理中心" hint="查看并管理长期对话中保存的记忆。">
      <RouterLink to="/m/chat/chat.memory">返回长期记忆对话 →</RouterLink>
    </PageHeading>
    <MemoryGovernancePanel standalone :focus-id="Number(route.query.record)" />
  </div>
</template>
<style scoped>
.center { max-width: 1000px; margin: auto; padding: clamp(.7rem, 3vw, 2rem); }
a { color:var(--primary); font-size:var(--fs-sm); }
</style>
