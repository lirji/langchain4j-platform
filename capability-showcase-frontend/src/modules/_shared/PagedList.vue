<script setup lang="ts" generic="T">
import { usePageSize } from '../work/preferences'
import { usePagination } from './pagination'
import PageNav from './PageNav.vue'
const listSize = usePageSize()
const props = defineProps<{ rows: readonly T[]; label: string }>()
const { items, page, go } = usePagination(() => props.rows, listSize)
</script>
<template>
  <slot :items="items" />
  <PageNav :size="listSize" :label="label" :count="rows.length" :page="page" @change="go" />
</template>
