<script setup lang="ts">
defineProps<{ draft: string; applied: string; clearsSelection?: boolean }>()
</script>
<template>
  <small v-if="draft.trim() !== applied" role="status" class="muted">
    新关键词尚未提交，当前{{ applied ? '按「' + applied + '」查询' : '未限定关键词' }}。<template
      v-if="clearsSelection"
    >提交新关键词会清空跨页选择。</template>
  </small>
</template>
