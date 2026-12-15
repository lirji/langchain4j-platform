<script setup lang="ts">
import { sizes } from './preferences'
const size = defineModel<number>({ required: true })
</script>
<template>
  <select aria-label="每页条数" v-model.number="size">
    <option v-for="s in sizes" :key="s" :value="s">每页 {{ s }} 条</option>
  </select>
</template>
