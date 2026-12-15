<script setup lang="ts">
import { ref, watch } from 'vue'
import { list, states, type Asset } from './assets'
import { useRead } from './read'
const props = defineProps<{ kind: string; label: string; modelValue?: string; empty: string }>()
const emit = defineEmits<{ 'update:modelValue': [value: string]; pick: [item: Asset] }>()
const text = ref(''),
  term = ref(''),
  offset = ref(0)
const options = useRead((ctx) => list(props.kind, ctx, offset.value, term.value, true))
function page(n: number) {
  offset.value = n
  if (!n) term.value = text.value.trim()
  void options.load()
}
watch(
  () => props.kind,
  () => {
    text.value = ''
    page(0)
  },
)
function select(id: string) {
  emit('update:modelValue', id)
  const row = options.data.value?.find((a) => a.id === id)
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
        @keydown.enter.prevent="page(0)"
      />
      <button type="button" class="link" @click="page(0)">搜索</button>
      <button type="button" v-if="offset" class="link" @click="page(offset - 50)">上一页</button>
      <button type="button" v-if="options.data.value?.length === 50" class="link" @click="page(offset + 50)">
        下一页
      </button>
    </div>
    <select
      :aria-label="label"
      :value="modelValue || ''"
      :disabled="options.busy.value"
      @change="select(($event.target as HTMLSelectElement).value)"
    >
      <option value="">{{ empty }}</option>
      <option
        v-if="modelValue && !options.data.value?.some((a) => a.id === modelValue)"
        :value="modelValue"
        disabled
      >
        当前绑定未在本页 · {{ modelValue }}
      </option>
      <option v-for="a in options.data.value" :key="a.id" :value="a.id">
        {{ a.title }} · v{{ a.revision }} · {{ states[a.state] }}
      </option>
    </select>
    <small v-if="options.error.value" class="problem">{{ options.error.value }}</small>
    <small v-else-if="!options.data.value?.length">{{
      options.busy.value ? '加载中…' : '本页没有可用发布版'
    }}</small>
  </fieldset>
</template>
