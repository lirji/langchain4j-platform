<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { computed, ref } from 'vue'
import { useRead } from './read'
import { governanceJson } from '../../api/governanceTransport'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { useHistoryStore } from '../../stores/history'
import { knowledgeDate } from '../rag/knowledgePresentation'
import ResultTable from '../_shared/ResultTable.vue'

interface Usage {
  tenant: string
  day: string
  timezone: string
  used: number | null
  budget: number
  enforced: boolean
  tokenStore: string
  usd: number | null
  costStore: string | null
  currency: string | null
}
const allowed = useSessionStore().credentialMode !== 'bearer' || useAuthStore().hasScope('usage.read')
const { data, busy, error, load } = useRead((ctx) => governanceJson<Usage>('/chat/usage', ctx), allowed)
const history = useHistoryStore()
const failed = ref(false)
const calls = computed(() =>
  history.entries
    .filter((e) => !failed.value || !e.ok)
    .map((e) => ({
      '时间（北京时间）': knowledgeDate(e.at),
      能力: e.capId,
      结果: e.ok ? '成功' : '未成功',
      HTTP: e.status,
      '耗时（毫秒）': e.elapsedMs,
      '追踪 ID': e.traceId,
    })),
)
</script>
<template>
  <div class="work">
    <PageHeading icon="pulse" title="用量与费用" hint="查看当日消耗、预算和计量状态。">
      <button v-if="allowed" class="btn btn--ghost" :disabled="busy" @click="load">刷新用量</button>
    </PageHeading>
    <section class="box stack">
      <div class="line">
        <h2>租户日用量</h2>
        <RouterLink to="/work/operations">查看模型趋势与费用排行 →</RouterLink>
      </div>
      <p v-if="!allowed">当前账号缺少 usage.read 权限，请联系组织管理员。</p>
      <p v-else-if="error" class="problem">{{ error }}</p>
      <p v-else-if="busy">正在查询计量服务…</p>
      <template v-else-if="data">
        <p class="muted">{{ data.tenant }} · {{ data.day }} · {{ data.timezone }}</p>
        <div class="line token-balance">
          <strong>已用 Token</strong><span>{{ data.used?.toLocaleString() ?? '未启用计量' }}</span>
        </div>
        <progress
          v-if="data.used != null && data.budget > 0"
          class="budget-meter" :class="{ reached: data.used >= data.budget }"
          :max="data.budget"
          :value="data.used"
          aria-label="预算使用量"
        />
        <div class="line">
          <span>每日预算 · {{ data.enforced ? '超额拦截' : '未启用拦截' }}</span
          ><strong>{{ data.budget.toLocaleString() }} Token</strong>
        </div>
        <p v-if="data.used != null" role="status" :class="data.used >= data.budget ? 'problem' : 'state'">
          {{
            data.used >= data.budget
              ? '已达到每日预算'
              : '剩余 ' + (data.budget - data.used).toLocaleString() + ' Token'
          }}
          <span v-if="data.budget > 0"> · 已使用 {{ Math.floor((data.used * 100) / data.budget) }}%</span>
        </p>
        <div class="line divider">
          <span>预估费用 · 不用于结算</span
          ><strong>{{
            data.usd == null
              ? '未启用成本计量或未配置单价'
              : data.usd.toLocaleString('zh-CN', { maximumSignificantDigits: 8 }) +
                ' ' +
                (data.currency || 'USD')
          }}</strong>
        </div>
        <div class="line divider">
          <span>个人与租户请求次数 · 按请求计数，独立于 Token 预算</span>
          <RouterLink to="/work/operations#quota">查看请求次数配额 →</RouterLink>
        </div>
        <p class="muted">
          当日计数与运营账本范围不同，请勿相加。Token 统计范围为{{
            data.tokenStore === 'redis' ? '共用此 Redis 计数器的服务' : '当前服务实例'
          }}。
          <template v-if="data.usd != null">
            费用按{{ data.costStore === 'redis' ? '共用成本计数器的服务' : '当前服务实例' }}估算，
            仅涵盖参与计量且配置价格的模型调用，按配置币种展示，不换算汇率，不能用于结算。
          </template>
        </p>
      </template>
    </section>
    <details class="box">
      <summary>本次会话的调试记录 · 仅当前浏览器</summary>
      <div class="stack">
        <div class="line">
          <label><input type="checkbox" v-model="failed" /> 只看未成功</label>
        </div>
        <p class="muted">仅当前浏览器保留通用调试器最近 50 次调用。刷新或切换身份后清空。</p>
        <ResultTable v-if="calls.length" :rows="calls" />
        <p v-else class="empty">没有匹配的调用记录</p>
      </div>
    </details>
  </div>
</template>
