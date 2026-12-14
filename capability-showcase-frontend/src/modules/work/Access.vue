<script setup lang="ts">
import { computed, ref } from 'vue'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { useAbortable } from '../../composables/useAbortable'
import { humanizeError } from '../../api/errors'
import { OIDC_ENABLED, SCOPE_ALLOWLIST } from '../../config'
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
  version: number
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
  if (writing.value) return
  target.value = ''
  editRow.value = undefined
  message.value = ''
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
const writeRequest = useAbortable(),
  target = ref(''),
  editRow = ref<Entry>(),
  picked = ref<string[]>([]),
  choices = ref<string[]>([])
const message = ref(''),
  writing = ref(false)
const endpoint = () => '/auth/admin/' + tab.value + '/' + encodeURIComponent(target.value)
async function openRow(name: string) {
  if (!name) {
    target.value = ''
    editRow.value = undefined
    return
  }
  if (writing.value || name === '.' || name === '..') return
  const { signal } = writeRequest.fresh(),
    ctx = session.runContext(signal)
  target.value = name
  writing.value = true
  editRow.value = undefined
  message.value = ''
  try {
    const row = await governanceJson<Entry>(endpoint(), ctx)
    const options =
      tab.value === 'users'
        ? (await rows<Entry>('/auth/admin/roles', ctx)).map((v) => v.name!)
        : SCOPE_ALLOWLIST
    if (signal.aborted || !Number.isInteger(row.version)) return
    picked.value = [...(tab.value === 'users' ? row.roles || [] : row.scopes || [])]
    choices.value = [...new Set([...options, ...picked.value])]
    editRow.value = row
  } catch (e) {
    if (!signal.aborted) message.value = humanizeError(e)
  } finally {
    writing.value = false
  }
}
async function commit() {
  const row = editRow.value
  if (
    !row ||
    writing.value ||
    !confirm(
      '确认更新本地' +
        tabs[tab.value] +
        ' ' +
        target.value +
        ' 的全部' +
        (tab.value === 'users' ? '角色' : '权限') +
        '为 ' +
        (picked.value.join('、') || '空') +
        '？',
    )
  )
    return
  const { signal } = writeRequest.fresh()
  writing.value = true
  message.value = ''
  try {
    const user = tab.value === 'users'
    await governanceJson(
      endpoint() + (user ? '/roles' : ''),
      session.runContext(signal),
      'PUT',
      user ? { roles: picked.value } : { scopes: picked.value, description: row.description },
      row.version,
    )
    if (signal.aborted) return
    message.value = '已更新，请重新登录使权限生效。'
    editRow.value = undefined
    void load()
  } catch (e) {
    if (!signal.aborted) message.value = humanizeError(e) + ' 请重新读取详情核对版本。'
  } finally {
    writing.value = false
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
      <p class="muted">维护 auth-service 本地角色及权限，不包含外部 Casdoor 组织目录。</p>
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
      <template v-if="data?.length && (tab === 'users' || tab === 'roles')">
        <label
          >编辑{{ tab === 'users' ? '成员角色' : '角色权限' }}
          <select
            :disabled="writing"
            :value="target"
            @change="openRow(($event.target as HTMLSelectElement).value)"
          >
            <option value="">选择本页记录</option>
            <option v-for="entry in data" :key="entry.username || entry.name">
              {{ entry.username || entry.name }}
            </option>
          </select></label
        >
        <fieldset class="row" v-if="editRow" :disabled="writing">
          <legend>{{ target }} · v{{ editRow.version }}</legend>
          <label v-for="name in choices" :key="name"
            ><input type="checkbox" :value="name" v-model="picked" /> {{ name }}</label
          >
          <button class="btn btn--primary" @click="commit">确认更新</button
          ><button class="link" @click="openRow(target)">重读详情</button>
        </fieldset>
      </template>
      <p role="status">{{ message }}</p>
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
