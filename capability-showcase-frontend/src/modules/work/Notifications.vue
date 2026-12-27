<script setup lang="ts">
import PageHeading from '../_shared/PageHeading.vue'
import { usePageSize } from '../work/preferences'
const listSize = usePageSize()
import { watch, computed, ref } from 'vue'
import { usePagination } from '../_shared/pagination'
import PageNav from '../_shared/PageNav.vue'
import { knowledgeDate } from '../rag/knowledgePresentation'
import { useFeed } from './feed'
const { busy, error, data, load, isRead, attention, action, mark, saving, msg } = useFeed()
const onlyUnread = ref(false),
  keyword = ref('')
const filters = ['全部', '需关注', '审批', '任务', '模型与配额', '已办结']
import { inject } from 'vue'
import { routeLocationKey } from 'vue-router'
const category = ref(inject(routeLocationKey, null)?.query.view === 'attention' ? '需关注' : '全部')
function priority(id: string) {
  return !attention(id)
    ? 0
    : id.startsWith('task:') || id.startsWith('model:') || id.endsWith(':true')
      ? 2
      : 1
}
const selected = computed(() =>
  (data.value?.items || [])
    .filter((n) => (n.title + n.summary).toLowerCase().includes(keyword.value.trim().toLowerCase()))
    .filter(({ id }) => {
      switch (category.value) {
        case '已办结':
          return !attention(id)
        case '需关注':
          return attention(id)
        case '审批':
          return /^(review|approve|flow):/.test(id)
        case '模型与配额':
          return !/^(review|approve|flow|task):/.test(id)
        case '任务':
          return id.startsWith('task:')
        default:
          return true
      }
    })
    .sort((a, b) => priority(b.id) - priority(a.id)),
)
const unread = computed(() => selected.value.filter((n) => !isRead(n.id)))
const visible = computed(() => (onlyUnread.value ? unread.value : selected.value))
const { items: pageItems, page, go } = usePagination(() => visible.value, listSize)
function clearFilters() {
  category.value = '全部'
  keyword.value = ''
  onlyUnread.value = false
}
const pageUnread = computed(() => pageItems.value.filter((n) => !isRead(n.id)))
watch([onlyUnread, category, keyword], () => go(1))
</script>
<template>
  <div class="work">
    <PageHeading icon="bell" title="通知中心" hint="页面可见时每分钟更新一次。">
      <button class="btn btn--ghost" :disabled="busy || saving" @click="load">刷新</button>
    </PageHeading>
    <section class="box stack">
      <nav class="work-tabs" aria-label="通知分类">
        <button v-for="f in filters" :key="f" :aria-pressed="category === f" @click="category = f">
          {{ f }}
        </button>
      </nav>
      <div class="line">
        <input v-model="keyword" type="search" placeholder="搜索标题或摘要" aria-label="搜索通知" /><label
          ><input type="checkbox" v-model="onlyUnread" /> 只看未读（{{ unread.length }}）</label
        ><button
          class="link"
          :disabled="saving || !pageUnread.length"
          @click="mark(pageUnread.map((v) => v.id))"
        >
          {{ keyword || category === '全部' || visible.length > listSize ? '本页全部已读' : '本类全部已读' }}
        </button>
      </div>
      <div class="line">
        <small role="status">{{ data ? '匹配 ' + visible.length + ' 条。' : '' }}已读仅表示看过通知，需关注的事项仍需单独处理。</small>
        <button v-if="keyword || onlyUnread || category !== '全部'" class="link" @click="clearFilters">清除筛选</button>
      </div>
      <details>
        <summary>哪些通知需要关注？</summary>
        <p>
          待审批、预算复核、失败任务、模型告警和用量达到 80% 的配额提醒优先展示。标为已读不会处理对应事项。
        </p>
        <small>汇总最近 100 项已结束任务、50 项待办及最近 30 笔申请的结果。已读标记保存 30 天。</small>
      </details>
      <p class="problem" v-if="error || msg">{{ error || msg }}</p>
      <p class="problem" v-for="issue in data?.issues" :key="issue">{{ issue }}</p>
      <p v-if="busy">正在读取…</p>
      <p v-else-if="data && !visible.length">当前没有匹配的通知</p>
      <article class="line divider" :class="{ unread: !isRead(n.id) }" v-for="n in pageItems" :key="n.id">
        <div class="notice">
          <small
            >{{
              /^(review|approve|flow):/.test(n.id) ? '审批' : n.id.startsWith('task:') ? '任务' : '模型与配额'
            }}
            · {{ isRead(n.id) ? '已读' : '未读' }}</small
          ><br />
          <b :class="{ muted: isRead(n.id) }"
            ><span v-if="attention(n.id)" class="priority" :class="{ urgent: priority(n.id) === 2 }">{{
              priority(n.id) === 2 ? '优先处理' : '需关注'
            }}</span
            >{{ n.title }}</b
          >
          <p class="muted">
            {{ n.summary }} <time v-if="n.at">· {{ knowledgeDate(n.at) }} 北京时间</time>
          </p>
        </div>
        <div class="row">
          <RouterLink :to="n.link">{{ action(n.id) }} →</RouterLink
          ><button v-if="!isRead(n.id)" class="btn btn--ghost" :disabled="saving" @click="mark([n.id])">
            标为已读
          </button>
        </div>
      </article>
      <PageNav :size="listSize" label="通知" :page="page" :count="visible.length" @change="go" />
    </section>
  </div>
</template>

<style scoped>
.priority.urgent {
  color: var(--danger);
  background: var(--danger-soft);
}
details {
  font-size: 13px;
  color: var(--text-muted);
}
summary {
  cursor: pointer;
}
.notice {
  overflow-wrap: anywhere;
  flex: 1 1 300px;
  min-width: 0;
}
.priority {
  font-size: 12px;
  color: var(--primary);
  background: var(--primary-soft);
  padding: 3px 6px;
  margin-right: 8px;
  border-radius: 4px;
}
</style>
