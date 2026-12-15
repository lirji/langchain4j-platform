<script setup lang="ts">
import { useConfirmation } from '../work/confirmation'
const ask = useConfirmation()
import PagedList from '../_shared/PagedList.vue'
import { ref } from 'vue'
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
const catalog = useRead((ctx) => governanceJson<{ admin: boolean }>(root + '/catalog', ctx))
const { data, busy, error, load } = useRead((ctx) => rows<Plugin>(root + '/plugins', ctx))
const tools = useRead((ctx) => rows<string>(root + '/plugins/mcp/tools', ctx), false)
const submitting = ref(false),
  msg = ref(''),
  session = useSessionStore(),
  req = useAbortable()
async function toggle(p: Plugin) {
  if (
    submitting.value ||
    !(await ask(
      '确认在当前租户的智能体配置中' + (p.enabled ? '停用' : '启用') + p.name + '？变更影响后续调用。',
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
    <header class="line">
      <h1>插件市场</h1>
      <button class="btn btn--ghost" :disabled="busy || submitting" @click="load">刷新</button>
    </header>
    <p class="muted">展示平台登记的工具。租户管理员可控制本工作台的智能体工具绑定，不影响其他业务接口。</p>
    <p v-if="error || msg || catalog.error.value" class="problem">
      {{ error || msg || catalog.error.value }}
    </p>
    <PagedList :rows="data ?? []" label="插件" v-slot="{ items: subset }"
      ><section class="box stack" v-for="p in subset" :key="p.id">
        <div class="line">
          <h2>{{ p.name }}</h2>
          <span class="state">{{ !p.available ? '服务未配置' : p.enabled ? '已启用' : '已停用' }}</span>
        </div>
        <p>{{ p.description }}</p>
        <div class="row">
          <RouterLink v-if="p.enabled" to="/work/studio">绑定智能体 →</RouterLink>
          <button
            v-if="catalog.data.value?.admin"
            class="btn btn--ghost"
            :disabled="!p.available || submitting"
            @click="toggle(p)"
          >
            {{ p.enabled ? '停用' : '启用' }}
          </button>
          <button
            v-if="p.id === 'mcp' && p.available && catalog.data.value?.admin"
            class="btn btn--ghost"
            :disabled="tools.busy.value"
            @click="tools.load"
          >
            检查连接与工具
          </button>
        </div>
        <template v-if="p.id === 'mcp'"
          ><p v-if="!p.available" class="muted">需先在对话服务配置可信 MCP 服务并通过启动握手。</p>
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
