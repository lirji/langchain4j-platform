<script setup lang="ts">
import { states } from './assets'
import SizeSelect from './SizeSelect.vue'
const state = defineModel<string>('state', { required: true })
const sort = defineModel<string>('sort', { required: true })
const size = defineModel<number>('size', { required: true })
defineEmits<{ change: [] }>()
</script>
<template>
  <div class="row">
    <select aria-label="发布范围" v-model="state" @change="$emit('change')">
      <option value="">全部状态</option>
      <option v-for="(label, k) in states" :key="k" :value="k">{{ label }}</option>
    </select>
    <select aria-label="排序" v-model="sort" @change="$emit('change')">
      <option value="updated">最近更新</option>
      <option value="oldest">最早更新</option>
      <option value="title">按名称</option>
    </select>
    <SizeSelect v-model="size" @change="$emit('change')" />
  </div>
</template>
