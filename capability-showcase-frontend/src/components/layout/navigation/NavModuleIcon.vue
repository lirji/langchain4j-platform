<script setup lang="ts">
/**
 * 模块图标：按 moduleId 渲染受控本地 inline SVG（线性、单色 currentColor）。
 * 绝不使用 v-html / 远程内容。未知模块回退通用网格图标。
 */
defineProps<{ name: string }>()
</script>

<template>
  <svg
    class="nav-mod-icon"
    width="15"
    height="15"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    stroke-width="1.7"
    stroke-linecap="round"
    stroke-linejoin="round"
    aria-hidden="true"
  >
    <path v-if="name === 'outline'" d="M4 6h1m4 0h11M4 12h1m4 0h11M4 18h1m4 0h11" />
    <path v-else-if="name === 'external'" d="M10 5H4v15h15v-6M14 4h6v6m0-6L10 14" />
    <template v-else-if="name === 'keyboard'">
      <rect x="2" y="5" width="20" height="14" rx="2" />
      <path d="M6 9h.1m4 0h.1m4 0h.1m4 0h.1M6 12h.1m4 0h.1m4 0h.1m4 0h.1M8 15h8" />
    </template>
    <template v-else-if="name === 'help'">
      <circle cx="12" cy="12" r="9" />
      <path d="M9.5 9a2.5 2.5 0 1 1 4 2c-1 .7-1.5 1.2-1.5 2.4m0 3.1v.1" />
    </template>
    <path v-else-if="name === 'dark'" d="M20 14a8 8 0 0 1-10-10 8.5 8.5 0 1 0 10 10Z" />
    <template v-else-if="name === 'light'">
      <circle cx="12" cy="12" r="4" />
      <path d="M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5" />
    </template>
    <template v-else-if="name === 'system'">
      <rect x="3" y="4" width="18" height="13" rx="2" />
      <path d="M12 17v3m-4 0h8" />
    </template>
    <path v-else-if="name === 'bell'" d="M18 9a6 6 0 0 0-12 0c0 5-2 5-2 8h16c0-3-2-3-2-8M10 20q2 2 4 0" />
    <path v-else-if="name === 'pulse'" d="M2 12h5l3-8 4 16 3-8h5" />
    <path v-else-if="name === 'refresh'" d="M20 10a8 8 0 1 0 0 5M20 4v6h-6" />
    <path v-else-if="name === 'upload'" d="M4 15v5h16v-5M12 15V4m-5 5 5-5 5 5" />
    <path v-else-if="name === 'review'" d="M9 4H5v17h14V4h-4M9 3h6v4H9zM8 14l3 3 5-6" />
    <template v-else-if="name === 'chat'">
      <path d="M20 12.5a7 7 0 0 1-7 7 7.6 7.6 0 0 1-2.8-.5L5 20.5l1.4-4.1A7 7 0 1 1 20 12.5z" />
    </template>
    <template v-else-if="name === 'rag'">
      <path d="M12 3.5l8.5 4.5-8.5 4.5L3.5 8z" />
      <path d="M4 12l8 4.3 8-4.3" />
      <path d="M4 16l8 4.3 8-4.3" />
    </template>
    <template v-else-if="name === 'agent'">
      <rect x="7" y="7" width="10" height="10" rx="2" />
      <rect x="10.4" y="10.4" width="3.2" height="3.2" rx=".6" />
      <path d="M10 3.5v2.5M14 3.5v2.5M10 18v2.5M14 18v2.5M3.5 10H6M3.5 14H6M18 10h2.5M18 14h2.5" />
    </template>
    <template v-else-if="name === 'tasks'">
      <circle cx="12" cy="12" r="8" />
      <path d="M12 8v4.2l2.8 1.8" />
    </template>
    <template v-else-if="name === 'workflow'">
      <circle cx="7" cy="6" r="2.2" />
      <circle cx="7" cy="18" r="2.2" />
      <circle cx="17" cy="9" r="2.2" />
      <path d="M7 8.2v7.6" />
      <path d="M9.2 15.8H11c3 0 6-1.3 6-4.6" />
    </template>
    <template v-else-if="name === 'analytics'">
      <path d="M4 20h16" />
      <rect x="6" y="11" width="3" height="6" rx=".6" />
      <rect x="11" y="7" width="3" height="10" rx=".6" />
      <rect x="16" y="13" width="3" height="4" rx=".6" />
    </template>
    <template v-else-if="name === 'multimodal'">
      <rect x="4" y="4" width="16" height="16" rx="2.5" />
      <circle cx="9" cy="9.5" r="1.8" />
      <path d="M5 16.5l4-3.5 3.5 3 3-2.5 3.5 3" />
    </template>
    <template v-else-if="name === 'interop-eval'">
      <circle cx="10" cy="12" r="2" />
      <circle cx="17" cy="7" r="2" />
      <circle cx="17" cy="17" r="2" />
      <path d="M4 12h4" />
      <path d="M11.7 11l3.6-2.6" />
      <path d="M11.7 13l3.6 2.6" />
    </template>
    <template v-else-if="name === 'channel'">
      <path d="M21 4L11 14" />
      <path d="M21 4l-6.5 16.5-3.5-7.5L3.5 9.5z" />
    </template>
    <template v-else-if="name==='bell'">
      <path d="M5 10a7 7 0 0 1 14 0v4l2 3H3l2-3ZM10 20q2 3 4 0"/>
    </template>
    <template v-else-if="name==='review'">
      <path d="M8 5H5v16h14V5h-3M9 3h6v4H9zM8 14l3 3 5-6"/>
    </template>
    <template v-else-if="name==='warning'">
      <path d="M12 3 2 20h20ZM12 9v4M12 16v.5"/>
    </template>
    <template v-else-if="name==='pulse'">
      <path d="M2 12h5l3-8 4 16 3-8h5"/>
    </template>
    <template v-else-if="name==='clock'">
      <circle cx="12" cy="12" r="9"/><path d="M12 7v5l4 2"/>
    </template>
    <template v-else-if="name==='search'">
      <circle cx="10" cy="10" r="7"/><path d="m15 15 6 6"/>
    </template>
    <template v-else-if="name==='refresh'">
      <path d="M20 10a8 8 0 1 0-2 8M20 4v6h-6"/>
    </template>
    <template v-else-if="name==='upload'">
      <path d="M12 16V3M6 9l6-6 6 6M4 15v5h16v-5"/>
    </template>
    <template v-else-if="name==='refund'">
      <path d="M9 4 3 10l6 6M3 10h11a6 6 0 0 1 0 12"/>
    </template>
    <template v-else>
      <rect x="4" y="4" width="16" height="16" rx="2.5" />
      <path d="M9 4v3M15 4v3M4 9h3M4 15h3M17 9h3M17 15h3M9 17v3M15 17v3" />
    </template>
  </svg>
</template>

<style scoped>
.nav-mod-icon {
  display: block;
}
</style>
