<script setup lang="ts">
import { ref, computed } from 'vue'
import { history, states } from './assets'
import { useRead } from './read'
import ReleaseImpact from './ReleaseImpact.vue'
import { knowledgeDate } from '../rag/knowledgePresentation'
const props = defineProps<{ id: string }>()
const { data, busy, error, load } = useRead((ctx) => history(props.id, ctx), false)
const i = ref(0)
const changes = computed(() => {
  const rows = data.value || [],
    newer = rows[i.value],
    older = rows[i.value + 1]
  if (!newer || !older) return []
  const keys = {
    title: '名称',
    state: '状态',
    prompt: '提示词',
    model: '模型或依赖',
    library: '知识集合',
    documents: '文档',
    locations: '目录与标签',
    tool: '工具',
    fallback: '备用',
    rpm: '每分钟限额',
    provider: '供应商',
    pins: '锁定版本',
  }
  const values = (v: typeof newer): Record<string, unknown> => ({
    ...v.config,
    title: v.title,
    state: states[v.state],
  })
  const a = values(older),
    b = values(newer)
  return Object.entries(keys)
    .filter(([k]) => JSON.stringify(a[k]) !== JSON.stringify(b[k]))
    .map(([k, label]) => ({ label, from: a[k], to: b[k] }))
})
</script>
<template>
  <section class="stack">
    <button class="link" :disabled="busy" @click="i = 0; load()">
      {{ busy ? '正在读取配置版本…' : '核对配置版本与影响' }}
    </button>
    <p v-if="error" class="problem">{{ error }}</p>
    <template v-if="data"
      ><p>仅展示本人有权查看的版本。请按时间核对，审计请求未记录版本号。</p>
      <template v-if="data.length > 1"
        ><select v-model.number="i" aria-label="审计版本对比">
          <option v-for="(v, n) in data.slice(0, -1)" :key="v.revision" :value="n">
            v{{ data[n + 1].revision }} → v{{ v.revision }} · {{ knowledgeDate(v.createdAt) }}
          </option>
        </select>
        <p v-if="!changes.length">配置未变</p>
        <div v-for="d in changes" :key="d.label" class="divider">
          <b>{{ d.label }}</b>
          <p>原值 {{ d.from ?? '—' }}</p>
          <p>新值 {{ d.to ?? '—' }}</p>
        </div></template
      >
      <p v-else>可见版本不足两个</p>
      <ReleaseImpact v-if="data.length" :id="id"
    /></template>
  </section>
</template>
