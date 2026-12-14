<script setup lang="ts">
import { useRoute } from 'vue-router'
import MemoryGovernancePanel from './MemoryGovernancePanel.vue'
const route = useRoute()
</script>
<template>
  <main class="center">
    <header>
      <h1>记忆管理中心</h1>
      <RouterLink to="/m/chat/chat.memory">返回长期记忆对话 →</RouterLink>
    </header>
    <MemoryGovernancePanel standalone :focus-id="Number(route.query.record)" />
  </main>
</template>
<style scoped>
.center { max-width: 1000px; margin: auto; padding: clamp(.7rem, 3vw, 2rem); }
header { display:flex; flex-wrap:wrap; gap:.6rem; align-items:center; justify-content:space-between; }
h1 { margin:0; font-size:1.5rem; }
a { color:var(--primary); font-size:var(--fs-sm); }
</style>
