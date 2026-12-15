<script setup lang="ts">
import { ref } from 'vue'
import AssetPicker from './AssetPicker.vue'
import { useConfirmation } from './confirmation'
import { useAbortable } from '../../composables/useAbortable'
import { governanceJson } from '../../api/governanceTransport'
import { humanizeError } from '../../api/errors'
import { useSessionStore } from '../../stores/session'
import { root } from './assets'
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
const q = ref(''),
  ids = ref(['', '']),
  busy = ref(false),
  question = ref('')
const results = ref<{ data?: Result; error?: string; score?: number }[]>([])
async function run() {
  if (busy.value || !q.value.trim() || ids.value.some((v) => !v) || ids.value[0] === ids.value[1]) return
  if (!(await ask('将向两条已发布路由分别提交同一问题，可能产生两笔费用。确认运行？'))) return
  const { signal } = request.fresh()
  busy.value = true
  question.value = q.value.trim()
  results.value = [{}, {}]
  await Promise.all(
    ids.value.map(async (id, i) => {
      try {
        const data = await governanceJson<Result>(
          root + '/compare/route/' + encodeURIComponent(id),
          session.runContext(signal),
          'POST',
          { question: question.value },
        )
        if (!signal.aborted) results.value[i] = { data }
      } catch (e) {
        if (!signal.aborted) results.value[i] = { error: humanizeError(e) }
      }
    }),
  )
  busy.value = false
}
</script>
<template>
  <details class="work box duel">
    <summary>双模型对比</summary>
    <fieldset class="stack" :disabled="busy">
      <div class="pair">
        <AssetPicker
          v-for="(_, i) in ids"
          :key="i"
          kind="route"
          :label="'路由 ' + (i ? 'B' : 'A')"
          empty="选择已发布路由"
          v-model="ids[i]"
        />
      </div>
      <textarea
        aria-label="对比问题"
        rows="2"
        maxlength="4000"
        placeholder="输入同一个问题，比较实际模型的回答"
        v-model="q"
      />
      <button
        class="btn btn--primary"
        :disabled="!q.trim() || !ids[0] || !ids[1] || ids[0] === ids[1]"
        @click="run"
      >
        {{ busy ? '正在对比…' : '运行两条路由' }}
      </button>
    </fieldset>
    <p v-if="question">上次提交 · {{ question }}</p>
    <div class="pair" :aria-busy="busy">
      <section class="box stack" v-for="(r, i) in results" :key="i">
        <b>路由 {{ i ? 'B' : 'A' }}</b>
        <template v-if="r.data"
          ><strong>{{ r.data.answer.model }}{{ r.data.answer.fallback ? ' · 备用' : '' }}</strong
          ><small
            >{{ r.data.answer.elapsed }} ms · 输入 {{ r.data.answer.input ?? '—' }} / 输出
            {{ r.data.answer.output ?? '—' }} Token · 本次成功响应
            {{ r.data.usd == null ? '未计价' : '$' + r.data.usd }}</small
          >
          <p style="white-space: pre-wrap">{{ r.data.answer.reply }}</p>
          <label
            >本页质量评分<select v-model="r.score">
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
  padding: 12px;
  margin: 8px 0;
}
.pair {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(290px, 100%), 1fr));
  gap: 12px;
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
