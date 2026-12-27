<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { Candidate, KnowledgeDraft } from '../../api/knowledgeOperations'

const props = defineProps<{
  base: Candidate
  latest: Candidate
  local?: KnowledgeDraft
  allowMerge?: boolean
}>()
const emit = defineEmits<{ merge: [draft: KnowledgeDraft] }>()
const labels = { title: '标题', category: '类目', content: '正文', checks: '检查用例' }
type Field = keyof typeof labels
const fields = Object.keys(labels) as Field[]
const decisions = ref<Partial<Record<Field, 'local' | 'latest'>>>({})
const differentDocument = computed(() => props.base.documentId !== props.latest.documentId)
const sameRevision = computed(() => props.base.id === props.latest.id && props.base.version === props.latest.version)
const snapshots = computed(() => [
  { label: '基准', row: props.base, draft: props.base.draft },
  { label: '当前版本', row: props.latest, draft: props.latest.draft },
  ...(props.local ? [{ label: '本地草稿', row: props.base, draft: props.local }] : []),
])
function equals(a: KnowledgeDraft, b: KnowledgeDraft, field: Field) {
  if (field === 'checks') return a.checks.length === b.checks.length &&
    a.checks.every((v, i) => v.question === b.checks[i]?.question && v.requiredText === b.checks[i]?.requiredText)
  return (a[field] ?? '') === (b[field] ?? '')
}
// 检查用例的顺序和内容一起决定审核结果，冲突时整体选择，避免按下标误拼。
const changes = computed(() => fields.filter(field => !equals(props.base.draft, props.latest.draft, field)))
const conflicts = computed(() => changes.value.filter(field => props.local &&
  !equals(props.base.draft, props.local, field) && !equals(props.latest.draft, props.local, field)))
watch(() => [props.local, props.latest, props.base], () => { decisions.value = {} })
const ready = computed(() => props.allowMerge && !differentDocument.value && props.local &&
  conflicts.value.every(field => decisions.value[field]))
function merge() {
  if (!ready.value || !props.local) return
  const source = (field: Field) => changes.value.includes(field) && decisions.value[field] !== 'local'
    ? props.latest.draft : props.local!
  emit('merge', {
    title: source('title').title,
    category: source('category').category,
    content: source('content').content,
    checks: source('checks').checks.map(check => ({ ...check })),
  })
}
</script>

<template>
  <section class="comparison" aria-label="版本差异">
    <h4 v-if="differentDocument">跨文档对比 · 两份内容属于不同文档</h4>
    <p v-else-if="sameRevision">已选基准，选择另一条候选或刷新详情后可比较版本。</p>
    <h4 v-else>同一文档 · 修订 {{ base.version }} 与 {{ latest.version }}</h4>
    <p v-if="!sameRevision">
      {{ changes.length ? '变动字段 · ' + changes.map(k => labels[k]).join('、') : '标题、类目、正文和检查用例均一致' }}
    </p>
    <div class="ops-fields" :class="{ merging: local }">
      <section v-for="item in snapshots" :key="item.label" class="ops-evidence">
        <strong>{{ item.label }} · {{ item.draft.title }}</strong>
        <p>文档 {{ item.row.documentId }} · {{ item.row.release?.documentVersion ? 'v' + item.row.release.documentVersion : '尚无发布版本' }}</p>
        <p>候选 {{ item.row.id }} · 修订 {{ item.row.version }} · 类目 {{ item.draft.category || '未分类' }}</p>
        <p class="ops-content" tabindex="0" :aria-label="item.label + '正文'">{{ item.draft.content }}</p>
        <ol>
          <li v-for="(check, index) in item.draft.checks" :key="index">{{ check.question }} → {{ check.requiredText }}</li>
        </ol>
      </section>
    </div>
    <template v-if="allowMerge && local && !differentDocument">
      <p>仅一方修改的字段会自动合并。双方都改过的字段请逐项选择，合并后仍需手动保存。</p>
      <label v-for="field in conflicts" :key="field">
        {{ labels[field] }}冲突
        <select v-model="decisions[field]" class="form-control">
          <option :value="undefined" disabled>选择保留的内容</option>
          <option value="local">保留本地草稿</option>
          <option value="latest">采用当前版本</option>
        </select>
      </label>
      <button type="button" class="btn btn--ghost" :disabled="!ready" @click="merge">合并到草稿</button>
    </template>
  </section>
</template>

<style scoped>
.comparison {
  display: grid;
  min-width: 0;
  gap: var(--space-3);
  overflow-wrap: anywhere;
}
@container (min-width: 760px) {
  .comparison .ops-fields.merging { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
.comparison .ops-evidence {
  min-width: 0;
  margin: 0;
}
.comparison h4 { margin: 0; }
.comparison .btn { justify-self: start; }
.comparison ol { padding-left: var(--space-4); margin: 0; }
.comparison .ops-content { background: var(--surface); margin-block: var(--space-2); }
</style>
