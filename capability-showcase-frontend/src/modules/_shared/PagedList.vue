<script setup lang="ts" generic="T">
import { usePagination } from './pagination'
import PageNav from './PageNav.vue'
const props = defineProps<{ rows: readonly T[]; label: string }>()
const { items, page, go } = usePagination(() => props.rows)
</script>
<template>
  <slot :items="items" />
  <PageNav :label="label" :count="rows.length" :page="page" @change="go" />
</template>
