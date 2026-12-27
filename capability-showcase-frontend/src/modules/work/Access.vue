<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import { usePageSize } from './preferences'
import SizeSelect from './SizeSelect.vue'
const pageSize = usePageSize(),
  keyword = ref(''),
  term = ref('')
import { onBeforeRouteLeave } from 'vue-router'
import { computed, ref } from 'vue'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { useAbortable } from '../../composables/useAbortable'
import { humanizeError } from '../../api/errors'
import { OIDC_ENABLED, SCOPE_ALLOWLIST } from '../../config'
import { useRead, rows } from './read'
import { governanceJson } from '../../api/governanceTransport'
import PermissionSources from './PermissionSources.vue'
import ResultTable from '../_shared/ResultTable.vue'

const auth = useAuthStore()
const session = useSessionStore()
const bearer = session.credentialMode === 'bearer'
const me = useRead(
  (ctx) => governanceJson<{ username: string; tenant: string; scopes: string[] }>('/auth/me', ctx),
  !bearer,
)
const identity = computed(() => (bearer ? auth.user : me.data.value))
const personal = ref(true)
const tabs = { users: '成员', roles: '角色', groups: '用户组', tenants: '租户' }
type Tab = keyof typeof tabs
const tab = ref<Tab>('users')
const offset = ref(0)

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
  boundGroupCount: number
  boundTenantCount: number
}
const { data, busy, load, error } = useRead(
  (ctx) =>
    rows<Entry>(
      '/auth/admin/' +
        tab.value +
        (tab.value === 'users'
          ? '?offset=' +
            offset.value +
            '&limit=' +
            (pageSize.value + 1) +
            '&term=' +
            encodeURIComponent(term.value)
          : ''),
      ctx,
    ),
  false,
)
const compare = ref<string[]>([])
const matrix = computed(() => {
  const roles = (data.value || []).filter(
    (v) => v.name && (!compare.value.length || compare.value.includes(v.name)),
  )
  return [...new Set(roles.flatMap((r) => r.scopes || []))].sort().map((scope) => ({
    权限项: scope,
    ...Object.fromEntries(roles.map((r) => ['角色 · ' + r.name, r.scopes?.includes(scope) ? '有' : '—'])),
  }))
})
const entries = computed(() => (tab.value === 'users' ? data.value?.slice(0, pageSize.value) : data.value))
function select(key: Tab, position = 0) {
  if (writing.value || !discard()) return
  if (key === 'users' && !position) term.value = keyword.value.trim()
  personal.value = false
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
const blocked = ref(false)
const baseline = computed(() => (tab.value === 'users' ? editRow.value?.roles : editRow.value?.scopes) ?? [])
const added = computed(() => picked.value.filter((x) => !baseline.value.includes(x)))
const removed = computed(() => baseline.value.filter((x) => !picked.value.includes(x)))
const dirty = computed(() => !!editRow.value && !!(added.value.length || removed.value.length))
function discard() {
  return !dirty.value || confirm('离开将放弃 ' + target.value + ' 未保存的修改，确定继续？')
}
onBeforeRouteLeave(() => !writing.value && discard())
const scopeNames: Record<string, string> = {
  approve: '流程审批',
  'role-admin': '目录与配额管理',
  'usage.read': '用量与报表',
  chat: '对话',
  ingest: '知识入库',
  agent: '智能体',
  channel: '渠道',
  eval: '评测',
  vision: '视觉',
  voice: '语音',
  analytics: '分析',
  'public-ingest': '公共知识入库',
}
const endpoint = () => '/auth/admin/' + tab.value + '/' + encodeURIComponent(target.value)
function choose(event: Event) {
  const input = event.target as HTMLSelectElement
  if (!discard()) {
    input.value = target.value
    return
  }
  void openRow(input.value)
}
async function openRow(name: string, refresh = false) {
  const add = added.value,
    remove = removed.value
  const previous = baseline.value
  message.value = ''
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
  if (!refresh) editRow.value = undefined
  try {
    const row = await governanceJson<Entry>(endpoint(), ctx)
    const options =
      tab.value === 'users'
        ? (await rows<Entry>('/auth/admin/roles', ctx)).map((v) => v.name!)
        : SCOPE_ALLOWLIST
    if (signal.aborted) return
    const current = tab.value === 'users' ? row.roles : row.scopes
    if (!Number.isSafeInteger(row.version) || !Array.isArray(current))
      throw new Error('详情缺少版本或授权列表，请重新读取。')
    // 只保留手动增删的项目，避免完整旧草稿覆盖他人刚加入的授权。
    picked.value = refresh
      ? [...new Set([...current.filter((x) => !remove.includes(x)), ...add])]
      : [...current]
    choices.value = [...new Set([...options, ...current, ...picked.value])]
    editRow.value = row
    blocked.value = false
    if (refresh)
      message.value =
        '已重读。服务端新增 ' +
        list(current.filter((x) => !previous.includes(x))) +
        '，移除 ' +
        list(previous.filter((x) => !current.includes(x))) +
        '。已保留你的增删，请重新核对。'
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
    !dirty.value ||
    blocked.value ||
    writing.value ||
    !(await ask(
      '确认更新本地' +
        tabs[tab.value] +
        ' ' +
        target.value +
        ' 原有 ' +
        list(baseline.value) +
        '，更新全部' +
        (tab.value === 'users' ? '角色' : '权限') +
        '为 ' +
        (picked.value.join('、') || '空') +
        '？',
    ))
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
    message.value = target.value + ' 已更新。请相关成员重新登录后核对权限。'
    target.value = ''
    editRow.value = undefined
    void load()
  } catch (e) {
    if (!signal.aborted) {
      blocked.value = true
      message.value = humanizeError(e) + ' 草稿已保留，请重读详情并核对后再提交。'
    }
  } finally {
    writing.value = false
  }
}
</script>
<template>
  <div class="work">
    <PageHeading icon="workflow" title="账号与权限" hint="查看当前账号的访问范围，核对角色和权限来源。">
    </PageHeading>
    <nav class="work-tabs" aria-label="权限管理" v-if="identity?.scopes.includes('role-admin')">
      <button :aria-pressed="personal" :disabled="writing" @click="personal = true">本人权限</button>
      <button
        v-for="(label, key) in tabs"
        :key="key"
        :aria-pressed="!personal && tab === key"
        :disabled="writing"
        @click="personal && tab === key && data ? (personal = false) : select(key)"
      >
        {{ label }}
      </button>
    </nav>
    <section v-show="personal || !identity?.scopes.includes('role-admin')" class="box stack">
      <div class="line">
        <h2>当前身份</h2>
        <button class="link" v-if="!bearer" :disabled="me.busy.value || writing || dirty" @click="me.load">
          刷新身份
        </button>
      </div>
      <p v-if="me.busy.value">正在读取身份…</p>
      <p v-if="me.error.value" class="problem">{{ me.error.value }}</p>
      <template v-if="identity">
        <div class="row">
          <strong>{{ identity.username }}</strong
          ><span>租户 · {{ identity.tenant }}</span
          ><span class="state">{{ bearer ? (OIDC_ENABLED ? 'Casdoor' : '账号登录') : 'API Key' }}</span>
        </div>
        <div class="row">
          <span>当前权限 · {{ identity.scopes.length }} 项</span
          ><span class="state" v-for="s in identity.scopes" :key="s"
            >{{ scopeNames[s] ? scopeNames[s] + ' · ' : '' }}{{ s }}</span
          >
        </div>
      </template>
      <div class="row" v-if="identity">
        <RouterLink v-if="identity.scopes.includes('approve')" to="/work/approvals">处理审批 →</RouterLink>
        <RouterLink v-if="identity.scopes.includes('usage.read')" to="/work/usage">查看用量 →</RouterLink>
        <RouterLink v-if="identity.scopes.includes('role-admin')" to="/work/operations#department"
          >复核部门预算 →</RouterLink
        >
      </div>
      <p class="muted">
        {{
          !bearer
            ? 'API Key 的权限由密钥管理员配置。'
            : OIDC_ENABLED
              ? '单点登录权限由组织的 Casdoor 管理员配置。'
              : '账号权限由平台角色管理员配置。'
        }}{{ bearer ? '调整权限后请重新登录。' : '调整后请刷新身份。' }}以服务端校验为准。
      </p>
    </section>
    <section v-show="!personal" v-if="identity?.scopes?.includes('role-admin')" class="box stack">
      <h2>平台本地账号目录</h2>
      <p class="muted">这里只修改平台本地目录，不会变更 Casdoor 组织权限。保存需要服务端开启管理写入。</p>
      <details v-if="tab === 'roles' && data?.length">
        <summary>角色权限矩阵</summary>
        <p>勾选要比较的角色，留空展示全部本地角色。成员最终权限请到成员详情核对。</p>
        <div class="row">
          <label v-for="r in data" :key="r.name"
            ><input type="checkbox" :value="r.name" v-model="compare" />{{ r.name }}</label
          >
        </div>
        <ResultTable :rows="matrix" caption="角色对比" />
      </details>
      <form class="row toolbar" v-if="tab === 'users'" @submit.prevent="select('users')">
        <input
          type="search"
          v-model="keyword"
          maxlength="120"
          placeholder="跨页搜索账号或租户"
          aria-label="搜索账号或租户"
        />
        <button class="btn btn--ghost" :disabled="writing">查询成员</button>
        <SizeSelect v-if="!dirty && !writing" v-model="pageSize" @change="select('users')" />
      </form>
      <template v-if="data?.length && (tab === 'users' || tab === 'roles')">
        <label
          >编辑{{ tab === 'users' ? '成员角色' : '角色权限' }}
          <select aria-label="选择目录记录" :disabled="writing" :value="target" @change="choose">
            <option value="">选择本页记录</option>
            <option v-for="entry in entries" :key="entry.username || entry.name">
              {{ entry.username || entry.name }}
            </option>
          </select></label
        >
        <fieldset class="stack" v-if="editRow" :disabled="writing">
          <legend>{{ target }} · v{{ editRow.version }}</legend>
          <small v-if="tab === 'roles'"
            >直接分配 {{ editRow.assignedUserCount }} 人 · 绑定 {{ editRow.boundGroupCount }} 个用户组、{{
              editRow.boundTenantCount
            }}
            个租户</small
          >
          <div class="row">
            <label v-for="name in choices" :key="name"
              ><input type="checkbox" :value="name" v-model="picked" /> {{ name }}</label
            >
          </div>
          <div class="divider">
            <p>当前 · {{ list(baseline) }}</p>
            <p v-if="dirty">新增 · {{ list(added) }}　移除 · {{ list(removed) }}</p>
            <p v-else class="muted">尚无变更</p>
          </div>
          <div class="row">
            <button class="btn btn--primary" :disabled="!dirty || blocked" @click="commit">确认更新</button
            ><button class="link" @click="openRow(target, true)">重读详情</button>
            <button class="link" v-if="dirty" @click="picked = [...baseline]">还原选择</button>
          </div>
        </fieldset>
        <PermissionSources
          v-if="editRow && tab === 'users'"
          :key="target + ':' + editRow.version"
          :username="target"
        />
      </template>
      <p role="status" :class="{ problem: blocked && editRow }">
        {{ writing ? '正在处理，请稍候…' : message }}
      </p>
      <p v-if="busy">正在读取…</p>
      <p v-else-if="error" class="problem">{{ error }}</p>
      <p v-else-if="!data">选择上方类别加载目录</p>
      <ResultTable v-else-if="entries?.length" :rows="entries.map(present)" :server-page="tab === 'users'" />
      <p v-else class="empty">本页暂无记录</p>
      <div v-if="tab === 'users' && data" class="row">
        <button class="btn btn--ghost" :disabled="offset === 0" @click="select('users', offset - pageSize)">
          上一页
        </button>
        第 {{ offset / pageSize + 1 }} 页
        <button
          class="btn btn--ghost"
          :disabled="data.length <= pageSize"
          @click="select('users', offset + pageSize)"
        >
          下一页
        </button>
      </div>
    </section>
  </div>
</template>

<style scoped>
.state {
  white-space: normal;
  overflow-wrap: anywhere;
}
fieldset,
select {
  min-width: 0;
  max-width: 100%;
}
fieldset {
  border: 1px solid var(--border);
  border-radius: 10px;
  padding: 14px;
}
</style>
