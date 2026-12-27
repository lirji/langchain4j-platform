<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import PagedList from '../_shared/PagedList.vue'
import { computed, ref } from 'vue'
import { useDesk } from './desk'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useSessionStore } from '../../stores/session'
import { useAbortable } from '../../composables/useAbortable'
import { root } from './assets'
import { useRead, rows } from './read'
interface Plugin {
  id: string
  name: string
  description: string
  enabled: boolean
  available: boolean
}
import { useWorkspacePermissions } from './permissions'
const { can } = useWorkspacePermissions()
const catalog = useRead((ctx) => governanceJson<{ admin: boolean }>(root + '/catalog', ctx), can('role-admin'))
const { data, busy, error, load } = useRead((ctx) => rows<Plugin>(root + '/plugins', ctx))
const tools = useRead((ctx) => rows<string>(root + '/plugins/mcp/tools', ctx), false)
const submitting = ref(false),
  msg = ref(''),
  session = useSessionStore(),
  req = useAbortable()
const term = useDesk('plugins.term', () => ref(''))
const availability = useDesk('plugins.availability', () => ref(''))
const admin = computed(() => can('role-admin') && catalog.data.value?.admin)
function state(plugin: Plugin) {
  return !plugin.available ? '服务未配置' : plugin.enabled ? '已启用' : '已停用'
}
const results = computed(() => {
  const query = term.value.trim().toLowerCase()
  return (data.value ?? []).filter(
    (plugin) =>
      (!availability.value || availability.value === state(plugin)) &&
      [plugin.id, plugin.name, plugin.description].some((value) => value?.toLowerCase().includes(query)),
  )
})
function clearFilters() {
  term.value = ''
  availability.value = ''
}
function refresh() {
  msg.value = ''
  tools.reset()
  if (can('role-admin')) void catalog.load()
  void load()
}
async function toggle(p: Plugin) {
  if (
    !admin.value ||
    submitting.value ||
    !(await ask(
      '确认在当前租户的智能体配置中' + (p.enabled ? '停用' : '启用') + p.name + '？变更影响后续调用。',
      p.enabled ? '停用插件' : '启用插件',
    ))
  )
    return
  const { signal } = req.fresh()
  submitting.value = true
  msg.value = ''
  try {
    await governanceJson(root + '/plugins/' + p.id, session.runContext(signal), 'PUT', {
      enabled: !p.enabled,
    })
    if (!signal.aborted) await load()
  } catch (e) {
    if (!signal.aborted) msg.value = humanizeError(e)
  } finally {
    submitting.value = false
  }
}
</script>
<template>
  <div class="work">
    <PageHeading icon="channel" title="插件市场">
      <template #hint>
        <p class="muted">
          展示平台登记的工具。租户管理员可控制本工作台的智能体工具绑定，不影响其他业务接口。
        </p>
      </template>
      <button class="btn btn--ghost" :disabled="busy || catalog.busy.value || submitting" @click="refresh">刷新</button>
    </PageHeading>
    <p v-if="msg" class="problem" role="alert">{{ msg }}</p>
    <p v-if="error" class="problem" role="alert">
      插件列表加载失败。{{ error }} <button class="link" :disabled="submitting" @click="load">重试插件列表</button>
    </p>
    <p v-if="catalog.error.value && can('role-admin')" class="problem" role="alert">
      无法确认管理权限，暂不可更改插件状态。{{ catalog.error.value }}
      <button class="link" :disabled="submitting" @click="catalog.load">重试权限检查</button>
    </p>
    <p v-if="busy" class="skeleton" role="status">正在读取插件…</p>
    <div v-else-if="data" class="box stack">
      <div class="row toolbar">
        <input v-model="term" type="search" aria-label="搜索插件" placeholder="搜索名称、插件 ID 或说明" />
        <select v-model="availability" aria-label="插件状态">
          <option value="">全部状态</option>
          <option>已启用</option>
          <option>已停用</option>
          <option>服务未配置</option>
        </select>
        <button class="link" :disabled="!term && !availability" @click="clearFilters">重置</button>
      </div>
      <span class="muted" role="status">匹配 {{ results.length }} / {{ data.length }} 个插件</span>
      <p v-if="!results.length">
        {{ data.length ? '没有匹配的插件，请调整搜索条件。' : '当前没有已登记的插件。' }}
      </p>
    </div>
    <PagedList
      :key="JSON.stringify([term, availability])"
      :rows="results"
      label="插件"
      v-slot="{ items: subset }"
      ><section class="box stack" v-for="p in subset" :key="p.id">
        <div class="line">
          <h2>{{ p.name }}</h2>
          <span
            class="state"
            :data-status="!p.available ? 'unavailable' : p.enabled ? 'SUCCEEDED' : 'disabled'"
            >{{ state(p) }}</span
          >
        </div>
        <small
          >插件 ID <code>{{ p.id }}</code></small
        >
        <p>{{ p.description }}</p>
        <div class="row">
          <RouterLink v-if="p.enabled && p.available" to="/work/studio">绑定智能体 →</RouterLink>
          <button
            v-if="admin"
            class="btn btn--ghost"
            :disabled="!p.available || submitting"
            @click="toggle(p)"
          >
            {{ p.enabled ? '停用' : '启用' }}
          </button>
          <button
            v-if="p.id === 'mcp' && p.available && admin"
            class="btn btn--ghost"
            :disabled="tools.busy.value"
            @click="tools.load"
          >
            {{ tools.busy.value ? '检查中…' : '检查连接与工具' }}
          </button>
        </div>
        <p v-if="p.id === 'mcp' && !p.available" class="muted">
          需先在对话服务配置可信 MCP 服务并通过启动握手。
        </p>
        <template v-if="p.id === 'mcp' && admin && p.available">
          <p v-if="tools.error.value" class="problem">{{ tools.error.value }}</p>
          <p v-if="tools.data.value">连接正常 · {{ tools.data.value.length }} 个工具</p>
          <PagedList :rows="tools.data.value ?? []" label="插件工具" v-slot="{ items: toolPage }"
            ><ul>
              <li v-for="name in toolPage" :key="name">{{ name }}</li>
            </ul></PagedList
          ></template
        >
      </section></PagedList
    >
  </div>
</template>
