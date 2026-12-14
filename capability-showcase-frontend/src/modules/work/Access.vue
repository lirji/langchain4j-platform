<script setup lang="ts">
import { computed, ref } from 'vue'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { OIDC_ENABLED } from '../../config'
import { useRead, rows } from './read'
import { governanceJson } from '../../api/governanceTransport'
import ResultTable from '../_shared/ResultTable.vue'

const auth = useAuthStore()
const session = useSessionStore()
const bearer = session.credentialMode === 'bearer'
const me = useRead(
  (ctx) => governanceJson<{ username: string; tenant: string; scopes: string[] }>('/auth/me', ctx),
  !bearer,
)
const identity = computed(() => (bearer ? auth.user : me.data.value))
const tabs = { users: '成员', roles: '角色', groups: '用户组', tenants: '租户' }
type Tab = keyof typeof tabs
const tab = ref<Tab>('users')
const offset = ref(0)
const pageSize = 50
interface Entry {
  username?: string
  name?: string
  tenant: string
  enabled: boolean
  roles?: string[]
  groups?: string[]
  scopes?: string[]
  effectiveScopes?: string[]
  baseRoles?: string[]
  effectiveBaseScopes?: string[]
  description?: string
  memberCount: number
  assignedUserCount: number
}
const { data, busy, load, error } = useRead(
  (ctx) =>
    rows<Entry>(
      '/auth/admin/' +
        tab.value +
        (tab.value === 'users' ? '?offset=' + offset.value + '&limit=' + pageSize : ''),
      ctx,
    ),
  false,
)
function select(key: Tab, position = 0) {
  tab.value = key
  offset.value = position
  void load()
}
const list = (values?: string[]) => values?.join('、') || '—'
function present(row: Entry): Record<string, unknown> {
  switch (tab.value) {
    case 'users':
      return {
        账号: row.username,
        租户: row.tenant,
        状态: row.enabled ? '启用' : '停用',
        角色: list(row.roles),
        用户组: list(row.groups),
        有效权限: list(row.effectiveScopes),
      }
    case 'roles':
      return {
        角色: row.name,
        说明: row.description,
        权限: list(row.scopes),
        直接分配人数: row.assignedUserCount,
      }
    case 'groups':
      return {
        用户组: row.name,
        说明: row.description,
        成员数: row.memberCount,
        角色: list(row.roles),
        有效权限: list(row.effectiveScopes),
      }
    case 'tenants':
      return {
        租户: row.tenant,
        成员数: row.memberCount,
        基础角色: list(row.baseRoles),
        基础权限: list(row.effectiveBaseScopes),
      }
  }
}
</script>
<template>
  <div class="work">
    <h1>账号与权限</h1>
    <section class="box stack">
      <h2>当前身份</h2>
      <p v-if="me.error.value" class="problem">{{ me.error.value }}</p>
      <template v-if="identity">
        <div class="row">
          <strong>{{ identity.username }}</strong
          ><span>租户 · {{ identity.tenant }}</span
          ><span class="state">{{ bearer ? (OIDC_ENABLED ? 'Casdoor' : '账号登录') : 'API Key' }}</span>
        </div>
        <div class="row">
          <span>当前权限</span><span class="state" v-for="s in identity.scopes" :key="s">{{ s }}</span>
        </div>
      </template>
      <p class="muted">
        {{
          OIDC_ENABLED ? '单点登录权限由组织的 Casdoor 管理员配置。' : '账号权限由平台角色管理员配置。'
        }}调整权限后请重新登录。以服务端校验为准。
      </p>
    </section>
    <section v-if="identity?.scopes?.includes('role-admin')" class="box stack">
      <h2>平台本地账号目录</h2>
      <p class="muted">只读查看 auth-service 的角色绑定，不包含外部 Casdoor 组织目录。</p>
      <div class="row">
        <button
          v-for="(label, key) in tabs"
          :key="key"
          class="btn"
          :class="tab === key ? 'btn--primary' : 'btn--ghost'"
          @click="select(key)"
        >
          {{ label }}
        </button>
      </div>
      <p v-if="busy">正在读取…</p>
      <p v-else-if="error" class="problem">{{ error }}</p>
      <p v-else-if="!data">选择上方类别加载目录</p>
      <ResultTable v-else-if="data.length" :rows="data.map(present)" />
      <p v-else class="empty">本页暂无记录</p>
      <div v-if="tab === 'users' && data" class="row">
        <button class="btn btn--ghost" :disabled="offset === 0" @click="select('users', offset - pageSize)">
          上一页
        </button>
        第 {{ offset / pageSize + 1 }} 页
        <button
          class="btn btn--ghost"
          :disabled="data.length < pageSize"
          @click="select('users', offset + pageSize)"
        >
          下一页
        </button>
      </div>
    </section>
  </div>
</template>
