<script setup lang="ts">
import { computed, ref } from 'vue'
import type { Asset } from './assets'
import PagedList from '../_shared/PagedList.vue'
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
          ><input v-if="asset.mine" type="checkbox" v-model="selected" :value="d.id" />{{ d.id }} ·
          {{ d.folder || '根目录' }} · {{ d.tags || '无标签' }}</label
        >
      </PagedList>
      <p v-if="!shown.length">此范围没有文档</p>
      <template v-if="asset.mine"
        ><p>已选 {{ selected.length }} 份。移动并替换标签只更新集合草稿，留空表示根目录或清空标签。</p>
        <div class="row">
          <input v-model.trim="target" maxlength="120" placeholder="目标路径，如 财务/退款" /><input
            v-model.trim="tags"
            maxlength="120"
            placeholder="新标签，以逗号分隔"
          />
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
