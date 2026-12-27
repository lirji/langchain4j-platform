<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { list, states, type Asset } from './assets'
import { useRead } from './read'
const props = defineProps<{ kind: string; label: string; modelValue?: string; empty: string }>()
const emit = defineEmits<{ 'update:modelValue': [value: string]; pick: [item: Asset] }>()
const text = ref(''),
  term = ref(''),
  offset = ref(0)
// 多取一条仅用于判断下一页，避免恰好满页时进入空页。
const size = 50
const options = useRead((ctx) => list(props.kind, ctx, offset.value, term.value, true, size + 1))
const visible = computed(() => options.data.value?.slice(0, size) ?? [])
function search() {
  term.value = text.value.trim()
  page(0)
}
function onEnter(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  search()
}
function page(n: number) {
  offset.value = n
  void options.load()
}
watch(
  () => props.kind,
  () => {
    text.value = ''
    search()
  },
)
function select(id: string) {
  emit('update:modelValue', id)
  const row = visible.value.find((a) => a.id === id)
  if (row) emit('pick', row)
}
</script>
<template>
  <fieldset class="stack" @input.stop @change.stop>
    <legend>{{ label }}</legend>
    <div class="row toolbar">
      <input
        type="search"
        v-model="text"
        :aria-label="'搜索' + label"
        maxlength="120"
        placeholder="搜索已发布的名称"
        @keydown.enter="onEnter"
      />
      <button type="button" class="link" @click="search">搜索</button>
      <button type="button" v-if="offset" class="link" @click="page(offset - size)">上一页</button>
      <button
        v-if="(options.data.value?.length ?? 0) > size"
        type="button"
        class="link"
        @click="page(offset + size)"
      >
        下一页
      </button>
    </div>
    <small v-if="text.trim() !== term">尚未搜索，当前条件：{{ term || '全部已发布' }}</small>
    <select
      :aria-label="label"
      :value="modelValue || ''"
      :disabled="options.busy.value"
      @change="select(($event.target as HTMLSelectElement).value)"
    >
      <option value="">{{ empty }}</option>
      <option
        v-if="modelValue && !visible.some((a) => a.id === modelValue)"
        :value="modelValue"
        disabled
      >
        当前绑定未在本页 · {{ modelValue }}
      </option>
      <option v-for="a in visible" :key="a.id" :value="a.id">
        {{ a.title }} · v{{ a.revision }} · {{ states[a.state] }}
      </option>
    </select>
    <small v-if="options.error.value" class="problem">
      {{ options.error.value }}
      <button type="button" class="link" @click="options.load()">重试本页</button>
    </small>
    <small v-else-if="!options.data.value?.length">{{
      options.busy.value ? '加载中…' : '本页没有可用发布版'
    }}</small>
  </fieldset>
</template>
