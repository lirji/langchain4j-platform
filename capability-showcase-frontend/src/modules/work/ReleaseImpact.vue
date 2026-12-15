<script setup lang="ts">
import PagedList from '../_shared/PagedList.vue'
import { useRead, rows } from './read'
import { root, type Asset } from './assets'
const props = defineProps<{ id: string }>()
const impact = useRead((ctx) => rows<Asset>(root + '/assets/' + props.id + '/references', ctx), false)
const names: Record<string, string> = { agent: '智能体', prompt: '提示词', app: '应用' }
</script>
<template>
  <section class="stack">
    <button class="link" :disabled="impact.busy.value" @click="impact.load()">检查发布影响</button>
    <p class="problem" v-if="impact.error.value">{{ impact.error.value }}</p>
    <template v-if="impact.data.value">
      <small
        >以下为当前可见的生效引用（最多检查 51 个匹配候选）。更新或停用后，锁定版本的应用需重新发布。</small
      >
      <p v-if="!impact.data.value.length">未查到可见引用</p>
      <PagedList :rows="impact.data.value ?? []" label="发布影响" v-slot="{ items: subset }"
        ><p v-for="v in subset" :key="v.id">
          {{ names[v.kind] }} · {{ v.title }} · v{{ v.revision }} {{ v.config.pins ? ' · 已锁定' : '' }}
        </p></PagedList
      >
    </template>
  </section>
</template>
