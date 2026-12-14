<script setup lang="ts">
import { computed, ref } from 'vue'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useSessionStore } from '../../stores/session'
import { useAbortable } from '../../composables/useAbortable'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { root } from './assets'
import { rows, useRead } from './read'
import ResultTable from '../_shared/ResultTable.vue'
interface Event {
  at: number
  user: string
  operation: string
  resource: string
  status: number
  elapsed: number
  model?: string
  app?: string
  tokens?: number
  usd?: number
  trace?: string
}
interface Quota {
  user: string
  tenantLimit: number
  tenantUsed: number
  userLimit: number
  userUsed: number
  admin: boolean
}
const mode = ref('趋势'),
  session = useSessionStore(),
  request = useAbortable()
const offset = ref(0),
  user = ref(''),
  edit = ref(0),
  note = ref(''),
  saving = ref(false)
const events = useRead((ctx) => rows<Event>(root + '/events?offset=' + offset.value, ctx))
const quota = useRead((ctx) =>
  governanceJson<Quota>(root + '/quota?user=' + encodeURIComponent(user.value.trim()), ctx),
)
const by = ref('日期')
const days = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' })
const stats = computed(() => {
  const totals = new Map<
    string,
    { 分组: string; 次数: number; 失败: number; Token: number; 计费记录: number; 估算美元: number }
  >()
  for (const e of events.data.value || []) {
    if (e.operation !== 'MODEL') continue
    const k =
      (by.value === '日期'
        ? days.format(new Date(e.at))
        : by.value === '用户'
          ? e.user
          : by.value === '模型'
            ? e.model
            : e.app) || '未标记'
    const v = totals.get(k) || { 分组: k, 次数: 0, 失败: 0, Token: 0, 计费记录: 0, 估算美元: 0 }
    v.次数++
    if (e.status >= 400) v.失败++
    v.Token += e.tokens || 0
    if (e.usd != null) {
      v.计费记录++
      v.估算美元 += e.usd
    }
    totals.set(k, v)
  }
  return Array.from(totals.values())
    .map((v) => ({ ...v, 估算美元: v.计费记录 ? v.估算美元.toFixed(8) : '无计价数据' }))
    .sort((a, b) => a.分组.localeCompare(b.分组))
})
const maximum = computed(() => Math.max(1, ...stats.value.map((v) => v.次数)))
const records = computed(() =>
  (events.data.value || [])
    .filter((e) => (mode.value === '操作审计' ? e.operation !== 'MODEL' && e.operation !== 'GET' : true))
    .map((e) => ({
      时间: knowledgeDate(e.at),
      用户: e.user,
      操作: e.operation,
      模块: e.resource,
      状态: e.status,
      毫秒: e.elapsed,
      模型: e.model,
      应用: e.app,
      Token: e.tokens,
      估算美元: e.usd,
      请求标识: e.trace,
    })),
)
async function update(isTenant: boolean) {
  const q = quota.data.value
  if (!q || saving.value || !Number.isInteger(edit.value) || edit.value < 0 || edit.value > 100000000) return
  if (
    !confirm(
      '确认修改' +
        (isTenant ? '当前租户' : q.user) +
        '的每日请求上限为' +
        (edit.value || '不限') +
        '？立即生效。',
    )
  )
    return
  saving.value = true
  note.value = ''
  const { signal } = request.fresh()
  try {
    await governanceJson(root + '/quota', session.runContext(signal), 'PUT', {
      user: isTenant ? '' : q.user,
      limit: edit.value,
      expected: isTenant ? q.tenantLimit : q.userLimit,
    })
    if (!signal.aborted) {
      note.value = '已保存'
      await quota.load()
    }
  } catch (e) {
    if (!signal.aborted) note.value = humanizeError(e) + ' 请重新查询后核对。'
  } finally {
    saving.value = false
  }
}
function turn(n: number) {
  offset.value = n
  void events.load()
}
</script>
<template>
  <div class="work">
    <header class="line">
      <h1>运营与审计</h1>
      <RouterLink to="/work/usage">当日预算</RouterLink>
    </header>
    <section class="box stack">
      <h2>每日请求配额</h2>
      <p v-if="quota.error.value" class="problem">{{ quota.error.value }}</p>
      <template v-if="quota.data.value"
        ><p>
          租户 {{ quota.data.value.tenantUsed < 0 ? '用量受限' : quota.data.value.tenantUsed }} /
          {{ quota.data.value.tenantLimit || '不限' }}　{{ quota.data.value.user }} ·
          {{ quota.data.value.userUsed }} / {{ quota.data.value.userLimit || '不限' }}
        </p>
        <small
          >北京时间零点重置。计入对话、智能体、分析、提取、视觉与语音模块的 POST
          请求，工作台只计生成与探测。与 Token 预算分别生效。</small
        >
        <template v-if="quota.data.value.admin"
          ><form class="row" @submit.prevent="quota.load">
            <input placeholder="用户 ID，留空查本人" v-model="user" maxlength="128" /><button
              class="btn btn--ghost"
              :disabled="saving"
            >
              查询用户
            </button>
          </form>
          <div class="row">
            <label
              >新上限（0 为不限） <input type="number" min="0" max="100000000" v-model.number="edit" /></label
            ><button class="btn btn--ghost" :disabled="saving" @click="update(false)">
              修改 {{ quota.data.value.user }} 配额</button
            ><button class="btn btn--ghost" :disabled="saving" @click="update(true)">修改租户配额</button>
          </div></template
        ></template
      >
      <p role="status">{{ note }}</p>
    </section>
    <section class="box stack">
      <div class="line">
        <div class="row">
          <button
            v-for="t in ['趋势', '调用记录', '操作审计']"
            :key="t"
            class="btn"
            :class="mode === t ? 'btn--primary' : 'btn--ghost'"
            @click="mode = t"
          >
            {{ t }}
          </button>
        </div>
        <button class="link" @click="turn(0)">刷新</button>
      </div>
      <small
        >已认证网关访问与对话服务模型调用，最多保留最近 30 天的 1 万条记录，每页 500
        条。趋势按本页有计量的模型请求汇总，缺少单价的调用不计费。</small
      >
      <p v-if="events.error.value" class="problem">{{ events.error.value }}</p>
      <p v-else-if="events.busy.value">正在读取…</p>
      <template v-else-if="mode === '趋势'"
        ><div class="row">
          <button
            v-for="k in ['日期', '模型', '应用', '用户']"
            :key="k"
            class="btn"
            :class="by === k ? 'btn--primary' : 'btn--ghost'"
            @click="by = k"
          >
            按{{ k }}
          </button>
        </div>
        <div v-for="r in stats.slice(0, 30)" :key="r.分组" class="bar">
          <span>{{ r.分组 }}</span
          ><progress :max="maximum" :value="r.次数" /><b>{{ r.次数 }} 次</b>
        </div>
        <ResultTable v-if="stats.length" :rows="stats" />
        <p v-else>当前页尚无模型调用</p></template
      >
      <ResultTable v-else-if="records.length" :key="mode" :rows="records" />
      <p v-else>本页没有匹配的记录</p>
      <div class="row">
        <button class="link" :disabled="!offset" @click="turn(offset - 500)">上一页</button
        >{{ offset / 500 + 1
        }}<button
          class="link"
          :disabled="events.data.value?.length !== 500 || offset >= 9500"
          @click="turn(offset + 500)"
        >
          下一页
        </button>
      </div>
    </section>
  </div>
</template>
<style scoped>
.bar {
  display: grid;
  grid-template-columns: 30% 1fr 65px;
  align-items: center;
  gap: 10px;
}
.bar progress {
  width: 100%;
  accent-color: var(--primary);
}
</style>
