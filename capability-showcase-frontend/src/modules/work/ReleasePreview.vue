<script setup lang="ts">
import PagedList from '../_shared/PagedList.vue'
import { governanceJson } from '../../api/governanceTransport'
import { root, states, type Asset } from './assets'
import { useRead } from './read'
const props = defineProps<{ asset: Asset }>()
const names: Record<string, string> = { agent: '智能体', route: '模型路由', library: '知识集合' }
const preview = useRead(async (ctx) => {
  async function resolve(kind: string, id?: string) {
    if (!id) throw new Error('缺少' + names[kind])
    const item = await governanceJson<Asset>(root + '/assets/' + encodeURIComponent(id), ctx)
    if (item?.kind !== kind || item.id !== id || !['TEAM', 'PERSONAL'].includes(item.state))
      throw new Error(names[kind] + '未发布或不可访问')
    return item
  }
  const app = props.asset.kind === 'app'
  const agent = app ? await resolve('agent', props.asset.config.model) : props.asset
  const route = await resolve('route', agent.config.model)
  const refs = app ? [agent, route] : [route]
  if (agent.config.library) refs.push(await resolve('library', agent.config.library))
  return refs
})
</script>
<template>
  <section class="preview">
    <div class="line">
      <b>{{ asset.kind === 'app' ? '本次发布将锁定的版本' : '当前引用的发布版' }}</b
      ><button class="link" :disabled="preview.busy.value" @click="preview.load">重新核对</button>
    </div>
    <p v-if="preview.busy.value" role="status">正在读取依赖版本…</p>
    <p v-else-if="preview.error.value" class="problem">
      依赖未确认，请检查发布状态与权限。{{ preview.error.value }}
    </p>
    <template v-else-if="preview.data.value">
      <PagedList :rows="preview.data.value ?? []" label="发布依赖" v-slot="{ items: subset }"
        ><div v-for="v in subset" :key="v.id" class="line divider">
          <span>{{ names[v.kind] }} · {{ v.title }}</span
          ><span>v{{ v.revision }} · {{ states[v.state] }}</span>
        </div></PagedList
      >
      <p v-if="preview.data.value.some((v) => v.state !== 'TEAM')" class="problem">
        含个人发布的资源。共享给租户前，请先共享这些资源或改用已共享的版本。
      </p>
      <small>以上为当前查询结果，实际版本以提交时服务器校验为准。</small>
    </template>
    <slot :personal="preview.data.value?.some((v) => v.state !== 'TEAM')" :checking="preview.busy.value" />
  </section>
</template>
<style scoped>
.preview {
  display: grid;
  gap: var(--work-group-gap);
  background: var(--surface-2);
  border-radius: var(--radius);
  padding: var(--space-4);
  grid-template-columns: minmax(0, 1fr);
}
</style>
