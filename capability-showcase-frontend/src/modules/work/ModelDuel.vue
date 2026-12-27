<script setup lang="ts">
import { computed, ref } from 'vue'
import AssetPicker from './AssetPicker.vue'
import { useConfirmation } from './confirmation'
import { useAbortable } from '../../composables/useAbortable'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useSessionStore } from '../../stores/session'
import { root, type Asset } from './assets'
type Result = {
  answer: {
    model: string
    elapsed: number
    input?: number
    output?: number
    reply: string
    fallback: boolean
  }
  usd?: number
}
const ask = useConfirmation(),
  session = useSessionStore(),
  request = useAbortable()
type RouteChoice = Pick<Asset, 'id' | 'title' | 'revision'>
type Outcome = {
  route: RouteChoice
  data?: Result
  error?: string
  score?: number
}
const q = ref('')
const routes = ref<(RouteChoice | undefined)[]>([undefined, undefined])
let confirming = false
const busy = ref(false)
const question = ref('')
const results = ref<Outcome[]>([])
const changed = computed(
  () =>
    results.value.length > 0 &&
    (question.value !== q.value.trim() ||
      results.value.some(
        ({ route }, i) =>
          route.id !== routes.value[i]?.id ||
          route.title !== routes.value[i]?.title ||
          route.revision !== routes.value[i]?.revision,
      )),
)
const duplicate = computed(() => !!routes.value[0] && routes.value[0]?.id === routes.value[1]?.id)
const label = (i: number) => (i ? '路由 B' : '路由 A')
function choose(i: number, { id, title, revision }: Asset) {
  routes.value[i] = { id, title, revision }
}
async function run() {
  const [a, b] = routes.value
  const prompt = q.value.trim()
  if (confirming || busy.value || !prompt || !a || !b || duplicate.value) return
  // 确认前固定两条路由和问题。服务端按 ID 执行，所选版本只描述选择时的状态。
  const pair = [a, b]
  const names = pair
    .map(
      (route, i) =>
        label(i) +
        '：' +
        route.title +
        (a.title === b.title ? '（' + route.id + '）' : '') +
        ' · v' +
        route.revision,
    )
    .join('；')
  confirming = true
  try {
    if (!(await ask(names + '。版本以执行时的发布版为准。将分别提交同一问题，可能产生两笔费用。确认运行？', '开始对比')))
      return
  } finally {
    confirming = false
  }
  busy.value = true
  try {
    const { signal } = request.fresh()
    question.value = prompt
    results.value = pair.map((route) => ({ route }))
    await Promise.all(
      pair.map(async (route, i) => {
        try {
          const data = await governanceJson<Result>(
            root + '/compare/route/' + encodeURIComponent(route.id),
            session.runContext(signal),
            'POST',
            { question: prompt },
          )
          if (signal.aborted) return
          if (!data?.answer || typeof data.answer.reply !== 'string') {
            results.value[i].error = '未收到有效回答，请先核对本次调用记录。'
            return
          }
          results.value[i].data = data
        } catch (e) {
          if (!signal.aborted) results.value[i].error = humanizeError(e)
        }
      }),
    )
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <details class="work box duel">
    <summary>双模型对比</summary>
    <fieldset class="stack" :disabled="busy">
      <div class="pair">
        <AssetPicker
          v-for="(route, i) in routes"
          :key="i"
          kind="route"
          :label="label(i)"
          empty="选择已发布路由"
          :model-value="route?.id"
          @update:model-value="!$event && (routes[i] = undefined)"
          @pick="choose(i, $event)"
          @refresh="choose(i, $event)"
        />
      </div>
      <small v-if="duplicate" class="problem" role="status">请选择两条不同的路由。</small>
      <textarea
        aria-label="对比问题"
        rows="2"
        maxlength="4000"
        placeholder="输入同一个问题，比较实际模型的回答"
        v-model="q"
      />
      <button
        class="btn btn--primary"
        :disabled="busy || !q.trim() || !routes[0] || !routes[1] || duplicate"
        @click="run"
      >
        {{ busy ? '正在对比…' : '运行两条路由' }}
      </button>
    </fieldset>
    <p v-if="question">上次提交 · {{ question }}</p>
    <small v-if="changed" role="status">路由或问题已更改，以下仍为上次对比结果。</small>
    <div class="pair" :aria-busy="busy">
      <section class="box stack" v-for="(r, i) in results" :key="i">
        <b>{{ label(i) }} · {{ r.route.title }}</b>
        <small
          >选择时版本 v{{ r.route.revision
          }}<template v-if="results[0].route.title === results[1].route.title">
            · {{ r.route.id }}</template
          ></small
        >
        <template v-if="r.data"
          ><strong>{{ r.data.answer.model }}{{ r.data.answer.fallback ? ' · 备用' : '' }}</strong
          ><small
            >{{ r.data.answer.elapsed }} ms · 输入 {{ r.data.answer.input ?? '—' }} / 输出
            {{ r.data.answer.output ?? '—' }} Token · 本次成功响应
            {{ r.data.usd == null ? '未计价' : '$' + r.data.usd }}</small
          >
          <p style="white-space: pre-wrap">{{ r.data.answer.reply }}</p>
          <label
            >{{ label(i) }} 质量评分<select v-model="r.score">
              <option :value="undefined">未评分</option>
              <option v-for="n in 5" :key="n" :value="n">{{ n }} 分</option>
            </select></label
          >
        </template>
        <p v-else>{{ r.error || '等待响应…' }}</p>
      </section>
    </div>
  </details>
</template>
<style scoped>
.duel {
  padding: var(--work-group-gap);
  margin: var(--work-gap) 0;
}
.pair {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(var(--card-min), 100%), 1fr));
  gap: var(--work-group-gap);
}
.pair > *,
fieldset {
  min-width: 0;
}
fieldset {
  border: none;
}
summary {
  cursor: pointer;
  font-weight: 600;
}
</style>
