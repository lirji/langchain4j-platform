<script setup lang="ts">
import PendingSearch from './PendingSearch.vue'
import PageHeading from '../_shared/PageHeading.vue'
import { scopeNames } from './permissions'
import { usePendingChanges, useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import { usePageSize } from './preferences'
import SizeSelect from './SizeSelect.vue'
const pageSize = usePageSize(),
  keyword = ref(''),
  term = ref('')
import { onBeforeRouteLeave } from 'vue-router'
import { computed, nextTick, ref } from 'vue'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { useAbortable } from '../../composables/useAbortable'
import { apiErrorCode, ApiError, humanizeError } from '../../api/errors'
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
const differencesOnly = ref(false)
const matrix = computed(() => {
  const roles = (data.value || []).filter(
    (v) => v.name && (!compare.value.length || compare.value.includes(v.name)),
  )
  return [...new Set(roles.flatMap((r) => r.scopes || []))]
    .sort()
    .filter((scope) => !differencesOnly.value || roles.some((r) => !r.scopes?.includes(scope)))
    .map((scope) => ({
      权限项: scopeNames[scope] ? scopeNames[scope] + ' · ' + scope : scope,
      ...Object.fromEntries(roles.map((r) => ['角色 · ' + r.name, r.scopes?.includes(scope) ? '有' : '—'])),
    }))
})
const entries = computed(() => (tab.value === 'users' ? data.value?.slice(0, pageSize.value) : data.value))
function resetSearch() {
  keyword.value = ''
  void select('users', 0, '')
}
async function select(key: Tab, position = 0, submitted?: string) {
  if (writing.value || !(await discard())) return
  if (submitted !== undefined) term.value = submitted
  if (tab.value !== key) {
    compare.value = []
    differencesOnly.value = false
  }
  membership.value = false
  personal.value = false
  target.value = ''
  editRow.value = undefined
  message.value = ''
  detailError.value = ''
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
const membership = ref(false)
const search = ref(''),
  filter = ref('')
const field = computed(() =>
  tab.value === 'roles'
    ? 'scopes'
    : tab.value === 'tenants'
      ? 'baseRoles'
      : tab.value === 'users' && membership.value
        ? 'groups'
        : 'roles',
)
const label = computed(
  () => ({ scopes: '权限', roles: '角色', groups: '用户组', baseRoles: '基础角色' })[field.value],
)
const baseline = computed(() => editRow.value?.[field.value] ?? [])
const displayRows = computed(() => entries.value?.map(present) ?? [])
function entryName(row: Entry) {
  return tab.value === 'users' ? row.username : tab.value === 'tenants' ? row.tenant : row.name
}
function matches(value: string, query: string, scope: boolean) {
  return (value + ' ' + (scope ? (scopeNames[value] ?? '') : ''))
    .toLowerCase()
    .includes(query.trim().toLowerCase())
}
const visibleScopes = computed(
  () => identity.value?.scopes.filter((s) => matches(s, search.value, true)) ?? [],
)
const visibleChoices = computed(() =>
  choices.value.filter((s) => matches(s, filter.value, field.value === 'scopes')),
)
const impact = computed(() => {
  const r = editRow.value
  if (!r) return ''
  if (tab.value === 'roles')
    return (
      '直接分配 ' +
      (r.assignedUserCount ?? '未知') +
      ' 人 · 绑定 ' +
      (r.boundGroupCount ?? '未知') +
      ' 个用户组、' +
      (r.boundTenantCount ?? '未知') +
      ' 个租户'
    )
  if (tab.value === 'users')
    return (
      (r.tenant ? '租户 ' + r.tenant + ' · ' : '') +
      '仅更新此成员的' +
      label.value +
      '，其他来源的授权仍会生效。'
    )
  return (
    '影响' +
    (tab.value === 'groups' ? '本组' : '整个租户') +
    '的全部成员（' +
    (r.memberCount == null ? '人数未知' : r.memberCount + ' 人') +
    '）。'
  )
})
const added = computed(() => picked.value.filter((x) => !baseline.value.includes(x)))
const removed = computed(() => baseline.value.filter((x) => !picked.value.includes(x)))
const dirty = computed(() => !!editRow.value && !!(added.value.length || removed.value.length))
usePendingChanges(() => dirty.value || writing.value)
function discard() {
  return !dirty.value || ask('离开将放弃 ' + target.value + ' 未保存的修改，确定继续？')
}
onBeforeRouteLeave(() => !writing.value && discard())
async function switchMembership(next: boolean) {
  if (writing.value || membership.value === next || !(await discard())) return
  membership.value = next
  await openRow(target.value)
}
const endpoint = () => '/auth/admin/' + tab.value + '/' + encodeURIComponent(target.value)
const editor = ref<HTMLElement>()
const detailError = ref('')
const retryDetail = ref<HTMLButtonElement>()
const grantFilter = ref<HTMLInputElement>()
function clearFilter() {
  filter.value = ''
  grantFilter.value?.focus()
}
const recordColumn = computed(
  () => ({ users: '账号', groups: '用户组', roles: '角色', tenants: '租户' })[tab.value],
)
async function inspectRecord(name: string) {
  if (writing.value || !name) return
  if (target.value !== name || !editRow.value) {
    if (!(await discard())) return
    await openRow(name)
  }
  await nextTick()
  editor.value?.focus({ preventScroll: true })
  editor.value?.scrollIntoView?.({ block: 'start' })
}
async function choose(event: Event) {
  const input = event.target as HTMLSelectElement
  if (!(await discard())) {
    input.value = target.value
    return
  }
  void openRow(input.value)
}
async function openRow(name: string, refresh = false) {
  const add = added.value,
    remove = removed.value
  const previous = baseline.value
  if (!refresh) filter.value = ''
  detailError.value = ''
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
    if (!row || entryName(row) !== name)
      throw new Error('返回的目录记录与选择不一致，请重新查询。')
    const current = row[field.value]
    const options =
      field.value === 'scopes'
        ? SCOPE_ALLOWLIST
        : (await rows<Entry>('/auth/admin/' + (field.value === 'groups' ? 'groups' : 'roles'), ctx)).flatMap(
            (v) => (v.name ? [v.name] : []),
          )
    if (signal.aborted) return
    if (
      !Number.isSafeInteger(row.version) ||
      !Array.isArray(current) ||
      current.some((item) => typeof item !== 'string' || !item.trim())
    )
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
    if (!signal.aborted) {
      // 重读失败时保留原基线和手动增删，不能继续按未核实的版本提交。
      blocked.value = true
      detailError.value = humanizeError(e)
    }
  } finally {
    writing.value = false
  }
  await nextTick()
  if (!signal.aborted && document.activeElement === document.body) {
    if (detailError.value) retryDetail.value?.focus()
    else editor.value?.focus()
  }
}
async function commit() {
  const row = editRow.value
  if (
    !row ||
    !dirty.value ||
    blocked.value ||
    writing.value ||
    !identity.value?.scopes.includes('role-admin')
  )
    return
  const selected = [...picked.value]
  if (
    !(await ask(
      '确认更新本地' +
        tabs[tab.value] +
        '「' +
        target.value +
        '」的' +
        label.value +
        '？ ' +
        impact.value +
        ' 新增 ' +
        list(added.value) +
        '，移除 ' +
        list(removed.value) +
        '。' +
        (!selected.length ? '将清空全部' + label.value + '。' : '') +
        (added.value.includes('role-admin') ? '将授予管理权限。' : ''),
    ))
  )
    return
  if (row !== editRow.value || writing.value || !identity.value?.scopes.includes('role-admin')) return
  const { signal } = writeRequest.fresh()
  writing.value = true
  message.value = ''
  try {
    const suffix = tab.value === 'users' ? '/' + field.value : tab.value === 'tenants' ? '/roles' : ''
    const payload = {
      [field.value === 'baseRoles' ? 'roles' : field.value]: selected,
      ...(['roles', 'groups'].includes(tab.value) ? { description: row.description } : {}),
    }
    await governanceJson(endpoint() + suffix, session.runContext(signal), 'PUT', payload, row.version)
    if (signal.aborted) return
    message.value = target.value + ' 已更新。请相关成员重新登录后核对权限。'
    target.value = ''
    editRow.value = undefined
    void load()
  } catch (e) {
    if (!signal.aborted) {
      blocked.value = true
      const status = e instanceof ApiError ? e.status : 0
      const reason =
        apiErrorCode(e) === 'last_admin'
          ? '必须保留至少一名启用的管理员。请先核对其他管理员的有效权限。'
          : status === 403
            ? '当前身份无权修改此记录。'
            : status === 409 || status === 412
              ? '记录已被修改。'
              : status === 503
                ? '管理写入暂不可用，请核对服务配置。'
                : humanizeError(e)
      message.value = reason + ' 草稿已保留，请重读详情并核对后再提交。'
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
        <div class="line">
          <h2>当前权限 · {{ identity.scopes.length }} 项</h2>
          <div v-if="identity.scopes.length" class="row">
            <input
              type="search"
              v-model="search"
              aria-label="筛选本人权限"
              placeholder="输入权限名称或代码"
            /><button v-if="search" class="link" @click="search = ''">清空筛选</button>
          </div>
        </div>
        <div class="grant-grid">
          <div class="grant" v-for="s in visibleScopes" :key="s">
            <strong>{{ scopeNames[s] || '自定义权限' }}</strong
            ><code>{{ s }}</code>
          </div>
        </div>
        <p v-if="!visibleScopes.length" role="status">
          {{
            identity.scopes.length
              ? '没有匹配的权限，请更换关键词。'
              : '此身份未返回权限项，请联系管理员核对。'
          }}
        </p>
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
        <div class="row">
          <label><input type="checkbox" v-model="differencesOnly" /> 仅看权限差异</label>
          <button type="button" v-if="compare.length" class="link" @click="compare = []">比较全部角色</button>
        </div>
        <p v-if="differencesOnly && (compare.length || data.length) < 2" role="status">
          请至少选择两个角色进行对比。
        </p>
        <ResultTable v-else-if="matrix.length" :rows="matrix" caption="角色对比" />
        <p v-else role="status">{{ differencesOnly ? '所选角色的权限一致。' : '所选角色未列出权限。' }}</p>
      </details>
      <form class="row toolbar" v-if="tab === 'users'" @submit.prevent="select('users', 0, keyword.trim())">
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
      <PendingSearch v-if="tab === 'users'" :draft="keyword" :applied="term" />
      <template v-if="data?.length">
        <div class="row" v-if="tab === 'users'">
          <button
            v-for="(title, index) in ['成员角色', '所属用户组']"
            :key="title"
            :disabled="writing"
            class="btn btn--ghost"
            :aria-pressed="membership === !!index"
            @click="switchMembership(!!index)"
          >
            {{ title }}
          </button>
        </div>
        <label
          >编辑{{ tabs[tab] }}的{{ label }}
          <select aria-label="选择目录记录" :disabled="writing" :value="target" @change="choose">
            <option value="">选择本页记录</option>
            <option v-for="entry in entries" :key="entryName(entry)" :value="entryName(entry)">
              {{ entryName(entry) }}
            </option>
          </select></label
        >
        <fieldset class="stack" v-if="editRow" ref="editor" tabindex="-1" :disabled="writing">
          <legend>{{ target }} · v{{ editRow.version }}</legend>
          <div class="grant-review" :class="{ paired: tab === 'users' }">
            <div class="grant-selection">
              <small>{{ impact }}</small>
              <div class="line">
                <strong>已选 {{ picked.length }} / {{ choices.length }} 项</strong
                ><input ref="grantFilter" type="search" v-model="filter" aria-label="筛选授权选项" :placeholder="'搜索' + label" />
                <button v-if="filter" class="link" type="button" @click="clearFilter">清除授权筛选</button>
              </div>
              <div class="grant-grid">
                <label
                  class="grant"
                  v-for="name in visibleChoices"
                  :key="name"
                  :class="{ chosen: picked.includes(name) }"
                >
                  <input type="checkbox" :value="name" v-model="picked" :aria-label="name" />
                  <span
                    >{{ name }}<small v-if="field === 'scopes'">{{ scopeNames[name] }}</small></span
                  >
                </label>
              </div>
              <p v-if="!visibleChoices.length">{{ filter ? '没有匹配项，已选内容保持不变。' : '暂无可选项' }}</p>
              <div class="divider">
                <p>当前 · {{ list(baseline) }}</p>
                <p v-if="dirty">
                  <span class="plus">新增 · {{ list(added) }}</span
                  >　<span class="minus">移除 · {{ list(removed) }}</span>
                </p>
                <p v-else class="muted">尚无变更</p>
              </div>
            </div>
            <PermissionSources
              class="grant-origins"
              v-if="tab === 'users'"
              :key="target + ':' + editRow.version"
              :username="target"
              :removed="removed"
              :membership="membership"
            />
            <div class="row">
              <button class="btn btn--primary" :disabled="!dirty || blocked" @click="commit">确认更新</button
              ><button v-if="!detailError" class="link" @click="openRow(target, true)">重读详情</button>
              <button class="link" v-if="dirty" @click="picked = [...baseline]">还原选择</button>
            </div>
          </div>
        </fieldset>
      </template>
      <div v-if="detailError" class="problem stack" role="alert">
        <p>{{ tabs[tab] }}「{{ target }}」的{{ label }}读取失败。{{ detailError }}</p>
        <p v-if="editRow">当前显示上次读取的内容，已保留你的选择。重试成功后请核对变更。</p>
        <div class="row">
          <button ref="retryDetail" type="button" class="btn btn--ghost" @click="openRow(target, !!editRow)">
            重试详情
          </button>
        </div>
      </div>
      <p v-else-if="writing || message" role="status" :class="{ problem: blocked && editRow }">
        {{ writing ? '正在处理，请稍候…' : message }}
      </p>
      <p v-if="busy">正在读取…</p>
      <p v-else-if="error" class="problem" role="alert">
        <template v-if="tab === 'users'">第 {{ offset / pageSize + 1 }} 页加载失败。</template>
        {{ error }} <button class="link" @click="load">重试</button></p>
      <p v-else-if="!data">选择上方类别加载目录</p>
      <ResultTable v-else-if="entries?.length" :rows="displayRows" :server-page="tab === 'users'">
        <template #first="{ row }">
          <button
            type="button"
            class="link"
            :disabled="writing"
            :aria-label="'核对' + tabs[tab] + ' ' + row[recordColumn]"
            :aria-pressed="target === row[recordColumn]"
            @click="inspectRecord(String(row[recordColumn]))"
          >
            {{ row[recordColumn] }} ↗
          </button>
        </template>
      </ResultTable>
      <p v-else-if="tab === 'users' && term && !offset" class="empty">
        没有找到与「{{ term }}」匹配的成员。
        <button class="link" @click="resetSearch">清除搜索</button>
      </p>
      <p v-else-if="tab === 'users' && offset" class="empty">本页已没有成员，请返回上一页。</p>
      <p v-else class="empty">本页暂无记录</p>
      <div v-if="tab === 'users' && (data || (offset && error))" class="row">
        <button class="btn btn--ghost" :disabled="offset === 0" @click="select('users', offset - pageSize)">
          上一页
        </button>
        第 {{ offset / pageSize + 1 }} 页
        <button
          class="btn btn--ghost"
          :disabled="(data?.length ?? 0) <= pageSize"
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
.grant-review,
.grant-selection {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  align-items: start;
  align-content: start;
  gap: var(--space-3);
}
.grant-review {
  gap: var(--space-5);
}
@media (min-width: 1366px) {
  .grant-review.paired {
    grid-template-columns: minmax(0, 2fr) minmax(0, 3fr);
    grid-template-rows: auto 1fr;
    row-gap: var(--space-3);
  }
  .grant-origins {
    grid-column: 2;
    grid-row: 1 / span 2;
  }
}
fieldset {
  margin: 0;
  scroll-margin-block-start: var(--space-4);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: var(--space-4);
}
.grant-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, var(--card-min)), 1fr));
  gap: var(--space-2);
}
.grant {
  display: flex;
  gap: var(--space-2);
  align-items: center;
  padding: var(--space-3);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  overflow-wrap: anywhere;
  min-width: 0;
}
div.grant {
  align-items: flex-start;
  flex-direction: column;
}
label.grant {
  cursor: pointer;
  flex-direction: row;
}
.grant code,
.grant small {
  display: block;
  color: var(--text-muted);
  font-size: var(--fs-sm);
}
.grant.chosen,
.grant:focus-within,
button[aria-pressed='true'].btn {
  background: var(--primary-soft);
  border-color: var(--primary);
  color: var(--primary);
}
.plus {
  color: var(--success);
}
.minus {
  color: var(--danger);
}
</style>
