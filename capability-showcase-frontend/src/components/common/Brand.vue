<template>
  <span class="lan-brand"><img :src="logo" alt="" />岚序<span>企业 AI 工作台</span></span>
</template>
<script setup lang="ts">
const logo = import.meta.env.BASE_URL + 'lan.svg'
</script>
