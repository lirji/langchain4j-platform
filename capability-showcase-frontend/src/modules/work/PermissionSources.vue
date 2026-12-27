<script setup lang="ts">
import { governanceJson } from '../../api/governanceTransport'
import { scopeNames } from './permissions'
import { useRead } from './read'

const props = defineProps<{ username: string }>()
interface Permissions {
  effectiveScopes: string[]
  sources: Record<string, string[]>
}
const { data, error, busy, load } = useRead((ctx) =>
  governanceJson<Permissions>(
    '/auth/admin/users/' + encodeURIComponent(props.username) + '/effective-permissions',
    ctx,
  ),
)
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
  <div class="stack divider">
    <div class="line">
      <h2>当前有效权限来源</h2>
      <button class="link" :disabled="busy" @click="load">刷新来源</button>
    </div>
    <small>来自本地目录，未保存的选择不会改变这里的结果。同一权限可由多处授予。</small>
    <p v-if="busy">正在读取权限来源…</p>
    <p v-else-if="error" class="problem">{{ error }}</p>
    <template v-else-if="data">
      <div class="row" v-for="scope in data.effectiveScopes" :key="scope">
        <b>{{ scopeNames[scope] || scope }}</b
        ><code v-if="scopeNames[scope]">{{ scope }}</code>
        <span class="state" v-for="item in data.sources?.[scope]" :key="item">{{ source(item) }}</span>
        <span v-if="!data.sources?.[scope]?.length">来源未提供</span>
      </div>
      <p v-if="!data.effectiveScopes?.length">没有返回有效权限</p>
    </template>
  </div>
</template>

<style scoped>
code,
.state {
  white-space: normal;
  overflow-wrap: anywhere;
}
</style>
