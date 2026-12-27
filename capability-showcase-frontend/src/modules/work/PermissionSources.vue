<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { governanceJson } from '../../api/governanceTransport'
import { scopeNames } from './permissions'
import { useRead } from './read'

const props = defineProps<{ username: string; removed: string[]; membership: boolean }>()
// 只标注当前返回的授权来源。新增角色可能引入其他来源，最终结果由服务端计算。
function removing(item: string) {
  return props.removed.some((name) =>
    props.membership ? item.startsWith('group:' + name + ':') : item === 'role:' + name,
  )
}
interface Permissions {
  effectiveScopes: string[]
  sources: Record<string, string[]>
}
const { data, error, busy, load } = useRead(async (ctx) => {
  const result = await governanceJson<Permissions>(
    '/auth/admin/users/' + encodeURIComponent(props.username) + '/effective-permissions',
    ctx,
  )
  if (
    !Array.isArray(result?.effectiveScopes) ||
    result.effectiveScopes.some((s) => typeof s !== 'string' || !s.trim())
  )
    throw new Error('权限清单格式异常，请刷新来源。')
  return result
})
const rows = computed(() =>
  [...new Set(data.value?.effectiveScopes)].map((scope) => {
    const raw = data.value?.sources?.[scope]
    const items =
      Array.isArray(raw) && raw.every((s) => typeof s === 'string' && s.trim()) ? [...new Set(raw)] : []
    const count = items.filter(removing).length
    return { scope, items, affected: count > 0, all: count > 0 && count === items.length }
  }),
)
const affected = computed(() => rows.value.filter((row) => row.affected))
const missing = computed(() => rows.value.filter((row) => !row.items.length).length)
const atRisk = computed(() => affected.value.filter((row) => row.all).length)
const onlyAffected = ref(false)
const expanded = ref(false)
// 先呈现所列来源将全部移除的权限，避免被未变动项挤出预览。
const ordered = computed(() => {
  const changed = [...affected.value].sort((a, b) => Number(b.all) - Number(a.all))
  return onlyAffected.value ? changed : changed.concat(rows.value.filter((row) => !row.affected))
})
const previewSize = 5
const visible = computed(() => (expanded.value ? ordered.value : ordered.value.slice(0, previewSize)))
watch(affected, (list) => {
  if (!list.length) onlyAffected.value = false
})
watch(onlyAffected, () => {
  expanded.value = false
})
function source(label: string) {
  const group = label.match(/^group:([^:]+):(.+)$/)
  if (group) return '用户组 ' + group[1] + ' · 角色 ' + group[2]
  if (label === 'direct') return '直接授予'
  return label
    .replace(/^role:/, '个人角色 · ')
    .replace(/^tenant:/, '租户角色 · ')
    .replace(/^group:/, '用户组 · ')
}
</script>
<template>
  <section class="origins" aria-label="当前有效权限来源">
    <div class="line">
      <h2>当前有效权限来源</h2>
      <button class="link" type="button" :disabled="busy" @click="load">刷新来源</button>
    </div>
    <p v-if="busy" role="status">正在读取权限来源…</p>
    <p v-else-if="error" role="alert" class="problem">{{ error }}</p>
    <template v-else-if="data && rows.length">
      <div class="summary" role="status">
        <strong>当前 {{ rows.length }} 项权限</strong>
        <span v-if="removed.length">涉及移除 {{ affected.length }} 项</span>
        <span v-if="atRisk" class="risk">{{ atRisk }} 项所列来源将全部移除</span>
        <span v-if="missing">{{ missing }} 项缺少来源，无法判断</span>
      </div>
      <small>仅核对当前目录中的来源。新增授权及保存后的有效权限以服务端为准。</small>
      <label v-if="affected.length" class="filter">
        <input v-model="onlyAffected" type="checkbox" />
        只看涉及移除的权限（{{ affected.length }}）
      </label>
      <ul>
        <li v-for="row in visible" :key="row.scope">
          <div class="permission-name">
            <strong>{{ scopeNames[row.scope] || '自定义权限' }}</strong>
            <code>{{ row.scope }}</code>
          </div>
          <div class="sources">
            <span
              v-for="item in row.items"
              :key="item"
              class="origin"
              :class="{ removing: removing(item) }"
            >
              {{ removing(item) ? '拟移除 · ' : '' }}{{ source(item) }}
            </span>
            <small v-if="!row.items.length">来源未提供</small>
            <strong v-else-if="row.all" class="risk">所列来源将全部移除，请核对新增授权。</strong>
            <small v-else-if="row.affected">仍有其他授权来源。</small>
          </div>
        </li>
      </ul>
      <button
        v-if="ordered.length > previewSize"
        class="link"
        type="button"
        :aria-expanded="expanded"
        @click="expanded = !expanded"
      >
        {{ expanded ? '收起权限' : '展开全部 ' + ordered.length + ' 项权限' }}
      </button>
    </template>
    <p v-else role="status">没有返回有效权限</p>
  </section>
</template>

<style scoped>
.origins {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-2);
  min-width: 0;
  overflow-wrap: anywhere;
}
.summary,
.filter,
.sources {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  align-items: center;
}
.summary {
  padding: var(--space-3);
  background: var(--surface-2);
  border-radius: var(--radius-sm);
}
.filter {
  flex-direction: row;
  cursor: pointer;
  justify-self: start;
}
ul {
  list-style: none;
  margin: 0;
  padding: 0;
}
li {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 3fr);
  gap: var(--space-3);
  align-items: start;
  border-top: 1px solid var(--border);
  padding-block: var(--space-2);
}
code {
  display: block;
  font-size: var(--fs-xs);
  color: var(--text-muted);
}
.origin {
  padding: var(--space-1) var(--space-2);
  border-radius: var(--radius-sm);
  font-size: var(--fs-sm);
  color: var(--primary);
  background: var(--primary-soft);
}
.origin.removing,
.risk {
  color: var(--danger);
}
.origin.removing {
  background: var(--danger-soft);
}
.sources strong,
.sources small {
  flex-basis: 100%;
  font-size: var(--fs-sm);
}
@media (max-width: 640px) {
  li {
    grid-template-columns: minmax(0, 1fr);
    gap: var(--space-1);
  }
  .permission-name {
    display: flex;
    flex-wrap: wrap;
    align-items: baseline;
    gap: var(--space-2);
  }
}
</style>
