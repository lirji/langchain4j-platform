<script setup lang="ts">
import { computed, ref, watch } from 'vue'
const content = defineModel<string>({ required: true })
const size = ref(500),
  index = ref(0),
  chunks = ref<string[]>([]),
  snapshot = ref(''),
  undo = ref('')
function split() {
  const chars = Array.from(content.value)
  chunks.value = []
  index.value = 0
  for (let i = 0; i < chars.length; i += size.value)
    chunks.value.push(chars.slice(i, i + size.value).join(''))
  snapshot.value = content.value
}
const next = computed(() => chunks.value.join('\n\n'))
const applied = ref('')
function apply() {
  undo.value = content.value
  applied.value = next.value
  content.value = next.value
  chunks.value = []
}
function revert() {
  content.value = undo.value
  undo.value = ''
}
watch(content, (v) => {
  if (v !== snapshot.value) chunks.value = []
  if (v !== applied.value) undo.value = ''
})
</script>
<template>
  <details class="work box">
    <summary>分段预览与编辑</summary>
    <p>按字符重排草稿，应用时在段落间插入空行。实际入库分段由服务端生成。</p>
    <div class="row">
      <select aria-label="分段长度" v-model.number="size">
        <option v-for="n in [200, 500, 1000]" :key="n" :value="n">{{ n }} 字</option>
      </select>
      <button type="button" class="link" :disabled="!content" @click="split">重新切分正文</button>
      <button type="button" class="link" v-if="undo" @click="revert">撤销分段</button>
    </div>
    <div v-if="chunks.length" class="stack">
      <div class="row">
        <button type="button" :disabled="!index" @click="index--">上一段</button>{{ index + 1 }} /
        {{ chunks.length
        }}<button type="button" :disabled="index + 1 >= chunks.length" @click="index++">下一段</button>
      </div>
      <small>{{ chunks[index - 1]?.slice(-100) }}</small
      ><textarea rows="5" v-model="chunks[index]" aria-label="编辑当前段" /><small>{{
        chunks[index + 1]?.slice(0, 100)
      }}</small>
      <button
        type="button"
        class="btn btn--ghost"
        :disabled="next.length > 50000 || !next.trim()"
        @click="apply"
      >
        应用到正文 · {{ next.length }} / 50000
      </button>
    </div>
  </details>
</template>
