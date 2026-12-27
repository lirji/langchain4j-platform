<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { useWorkspacePermissions } from './permissions'
import { useSessionStore } from '../../stores/session'
import { useAbortable } from '../../composables/useAbortable'
import { requestUuid } from '../../utils/requestUuid'
import { humanizeError } from '../../api/errors'
import { submitFeedback, type FeedbackReason } from '../../api/knowledgeOperations'
const props = defineProps<{ question: string; documents: { id: string; name: string }[] }>()
const { deniedScope } = useWorkspacePermissions()
const actions = computed(() => [
  { to: '/work/review', label: '审核与修订' },
  { to: '/work/quality', label: '从反馈建立评测集' },
].filter(({ to }) => !deniedScope(to)))
const session = useSessionStore()
const request = useAbortable()
const submit = ref<HTMLButtonElement>()
const result = ref<HTMLElement>()
const reason = ref<FeedbackReason>(props.documents.length ? 'INCORRECT' : 'NO_ANSWER')
const comment = ref(''),
  documentId = ref(''),
  problem = ref('')
const saving = ref(false),
  sent = ref(false)
let last = '',
  key = ''
async function send() {
  if (saving.value || sent.value) return
  const body = {
    question: props.question,
    reason: reason.value,
    documentId: documentId.value || null,
    comment: comment.value.trim(),
  }
  const fingerprint = JSON.stringify(body)
  if (fingerprint !== last) {
    key = requestUuid()
    last = fingerprint
  }
  const { signal } = request.fresh()
  saving.value = true
  problem.value = ''
  try {
    await submitFeedback({ ...body, idempotencyKey: key }, session.runContext(signal))
    if (!signal.aborted) sent.value = true
  } catch (e) {
    if (!signal.aborted) problem.value = humanizeError(e) + ' 原内容重试会沿用同一提交编号。'
  } finally {
    saving.value = false
    await nextTick()
    // 提交期间禁用表单会让焦点落到 body。用户已转到其他控件时保留其位置。
    const active = document.activeElement
    if (!signal.aborted && (active === document.body || active === submit.value)) {
      const target = sent.value ? result.value : submit.value
      target?.focus({ preventScroll: true })
      result.value?.scrollIntoView?.({ block: 'nearest' })
    }
  }
}
</script>
<template>
  <section class="stack divider">
    <h2>反馈本次检索</h2>
    <p>检索问题 · {{ question }}</p>
    <p v-if="sent" ref="result" tabindex="-1" role="status">反馈已记录，知识运营人员可在反馈收件箱中处理。</p>
    <form v-else class="stack" aria-label="本次检索反馈" @submit.prevent="send">
      <fieldset :disabled="saving" class="stack">
        <legend>仅提交问题、评价、所选文档 ID 和补充说明。请勿填写敏感信息。</legend>
        <div class="row">
          <label
            >评价<select v-model="reason">
              <option value="NO_ANSWER">未找到答案</option>
              <option v-if="documents.length" value="INCORRECT">内容不正确</option>
              <option v-if="documents.length" value="HELPFUL">有帮助</option>
            </select></label
          >
          <label v-if="documents.length"
            >关联文档<select v-model="documentId">
              <option value="">不关联</option>
              <option v-for="doc in documents" :key="doc.id" :value="doc.id">
                {{ doc.name }} · {{ doc.id }}
              </option>
            </select></label
          >
        </div>
        <label>补充说明<textarea v-model="comment" maxlength="4000" class="form-control" rows="2" /></label>
        <button ref="submit" class="btn btn--ghost">{{ saving ? '提交中…' : '提交检索反馈' }}</button>
      </fieldset>
      <p v-if="problem" ref="result" class="problem" role="alert">{{ problem }}</p>
    </form>
    <div v-if="actions.length" class="row">
      <RouterLink v-for="action in actions" :key="action.to" :to="action.to">{{ action.label }}</RouterLink>
    </div>
  </section>
</template>
<style scoped>
fieldset {
  min-width: 0;
  margin: 0;
  padding: 0;
  border: none;
}
select,
textarea {
  max-width: 100%;
}
</style>
