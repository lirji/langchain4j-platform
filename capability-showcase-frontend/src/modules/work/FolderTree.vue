<script setup lang="ts">
import { computed, ref } from 'vue'
import { useWorkspacePermissions } from './permissions'
import type { Asset } from './assets'
import PagedList from '../_shared/PagedList.vue'
const { can } = useWorkspacePermissions()
const props = defineProps<{ asset: Asset; busy: boolean }>()
const emit = defineEmits<{ move: [ids: string[], folder: string, tags: string] }>()
const selected = ref<string[]>([]),
  target = ref(''),
  tags = ref(''),
  folder = ref(''),
  term = ref('')
const entries = computed(() =>
  (props.asset.config.documents || []).map((id) => {
    const v = props.asset.config.locations?.[id]
    return { id, folder: v?.folder || '', tags: v?.tags || '' }
  }),
)
const branches = computed(() =>
  [
    ...new Set(
      entries.value.flatMap((d) =>
        d.folder
          .split('/')
          .map((_, i) =>
            d.folder
              .split('/')
              .slice(0, i + 1)
              .join('/'),
          )
          .filter(Boolean),
      ),
    ),
  ].sort(),
)
const shown = computed(() =>
  entries.value.filter(
    (d) =>
      (!folder.value || d.folder === folder.value || d.folder.startsWith(folder.value + '/')) &&
      (d.id + ' ' + d.tags).toLowerCase().includes(term.value.trim().toLowerCase()),
  ),
)
const editable = computed(() => props.asset.mine && can('ingest'))
const hiddenCount = computed(() => {
  const matches = new Set(shown.value.map((d) => d.id))
  return selected.value.filter((id) => !matches.has(id)).length
})
</script>
<template>
  <details>
    <summary>集合目录和标签 · {{ entries.length }} 份</summary>
    <div class="stack divider">
      <div class="row">
        <button class="link" @click="folder = ''">全部目录</button>
        <select v-model="folder" aria-label="集合目录">
          <option value="">全部目录</option>
          <option v-for="b in branches" :key="b" :value="b">
            {{ '　'.repeat(b.split('/').length - 1) }}↳ {{ b }}
          </option>
        </select>
        <input v-model="term" placeholder="筛选文档 ID、标签" aria-label="筛选集合目录" />
      </div>
      <PagedList :key="JSON.stringify([term, folder])" :rows="shown" label="目录文档" v-slot="{ items }">
        <label v-for="d in items" :key="d.id" class="row"
          ><input v-if="editable" type="checkbox" :disabled="busy" v-model="selected" :value="d.id" />{{ d.id }} ·
          {{ d.folder || '根目录' }} · {{ d.tags || '无标签' }}</label
        >
      </PagedList>
      <p v-if="!shown.length">此范围没有文档</p>
      <template v-if="editable">
        <div class="line">
          <span role="status">目录调整已选 {{ selected.length }} 份<template v-if="hiddenCount">，其中 {{ hiddenCount }} 份在筛选范围外</template></span>
          <button class="link" :disabled="busy || !selected.length" @click="selected = []">清空选择</button>
        </div>
        <small>保存会移动全部已选文档并替换标签，仅更新集合草稿。</small>
        <div class="row">
          <label>目标路径（留空移至根目录）
            <input v-model.trim="target" :disabled="busy" maxlength="120" placeholder="目标路径，如 财务/退款" />
          </label>
          <label>新标签（留空清除标签）
            <input v-model.trim="tags" :disabled="busy" maxlength="120" placeholder="新标签，以逗号分隔" />
          </label>
          <button
            class="btn btn--ghost"
            :disabled="busy || !selected.length || !asset.title.trim()"
            @click="
              emit(
                'move',
                selected,
                target
                  .split('/')
                  .map((s) => s.trim())
                  .filter(Boolean)
                  .join('/'),
                tags,
              )
            "
          >
            保存目录草稿
          </button>
        </div></template
      >
    </div>
  </details>
</template>
