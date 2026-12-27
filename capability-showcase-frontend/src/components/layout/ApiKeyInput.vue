<script setup lang="ts">
import { takeActionKey } from '../../utils/keyboard'
import { nextTick, ref } from 'vue'
import { useSessionStore } from '../../stores/session'
import { useCatalogStore } from '../../stores/catalog'

const session = useSessionStore()
const catalog = useCatalogStore()

const emit = defineEmits<{ saved: [] }>()
const chip = ref<HTMLButtonElement>()
const editing = ref(false)
const draft = ref('')
const inputEl = ref<HTMLInputElement | null>(null)

async function startEdit(): Promise<void> {
  editing.value = true
  draft.value = ''
  await nextTick()
  inputEl.value?.focus()
}

function save(): void {
  if (!draft.value.trim()) return
  session.setApiKey(draft.value)
  cancel()
  emit('saved')
  // 填 Key 后触发一次 live discovery 合并（best-effort）。
  void catalog.refreshLive()
}

function cancel(): void {
  draft.value = ''
  editing.value = false
  void nextTick(() => chip.value?.focus({ preventScroll: true }))
}

function clearKey(): void {
  session.clearApiKey()
  chip.value?.focus({ preventScroll: true })
}
</script>

<template>
  <div class="apikey">
    <template v-if="editing">
      <input
        ref="inputEl"
        v-model="draft"
        type="password"
        class="apikey__input"
        autocomplete="off"
        spellcheck="false"
        placeholder="粘贴 X-Api-Key（仅存于内存）"
        aria-label="API Key 输入（仅存于内存，不落盘）"
        @keydown.enter="takeActionKey($event) && save()"
        @keydown.esc="takeActionKey($event) && cancel()"
      />
      <div class="apikey__actions">
        <button type="button" class="apikey__btn" @click="cancel">取消</button>
        <button type="button" class="apikey__btn apikey__btn--primary" :disabled="!draft.trim()" @click="save">保存</button>
      </div>
    </template>

    <template v-else>
      <button
        type="button"
        ref="chip"
        class="apikey__chip"
        :data-set="session.hasApiKey"
        :title="session.hasApiKey ? '已设置 API Key（仅内存，尾 4 位可见）' : '未设置 API Key'"
        @click="startEdit"
      >
        <span class="apikey__lock" aria-hidden="true">🔑</span>
        <span v-if="session.hasApiKey" class="apikey__masked">{{ session.maskedApiKey }}</span>
        <span v-else>设置 API Key</span>
      </button>
      <button
        v-if="session.hasApiKey"
        type="button"
        class="apikey__btn"
        title="清除 API Key"
        @click="clearKey"
      >
        清除
      </button>
    </template>
  </div>
</template>

<style scoped>
.apikey,
.apikey__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
.apikey__actions {
  width: 100%;
  justify-content: flex-end;
}
.apikey__input {
  width: 100%;
  min-width: 0;
  padding: var(--space-2) var(--unit-10);
  font-family: var(--font-mono);
  font-size: var(--fs-sm);
  color: var(--text);
  background: var(--surface);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius);
}
.apikey button {
  min-height: var(--control-h);
  white-space: nowrap;
}
@media (pointer: coarse) {
  .apikey__input { font-size: var(--type-touch); }
  .apikey button { min-height: var(--nav-touch-min); }
}
.apikey__chip {
  display: inline-flex;
  align-items: center;
  gap: var(--unit-6);
  padding: var(--unit-6) var(--space-3);
  font-size: var(--fs-sm);
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px dashed var(--border-strong);
  border-radius: var(--radius);
}
.apikey__chip[data-set='true'] {
  color: var(--success);
  background: var(--success-soft);
  border-style: solid;
  border-color: var(--success-border);
}
.apikey__masked {
  font-family: var(--font-mono);
  letter-spacing: 0.06em;
}
.apikey__btn {
  padding: var(--unit-6) var(--space-3);
  font-size: var(--fs-sm);
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
}
.apikey__btn:hover {
  color: var(--text);
  background: var(--surface-3);
}
.apikey__btn--primary {
  color: var(--primary-fg);
  background: var(--primary);
  border-color: var(--primary);
}
.apikey__btn:disabled {
  border-color: var(--border);
  color: var(--text-muted);
  background: var(--surface-2);
  cursor: not-allowed;
}
.apikey__btn--primary:enabled:hover {
  background: var(--primary-hover);
  color: var(--primary-fg);
}
</style>
