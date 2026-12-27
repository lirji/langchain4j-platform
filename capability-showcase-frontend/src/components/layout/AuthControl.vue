<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useBreakpoint } from '../../composables/useBreakpoint'
import { RouterLink, useRouter } from 'vue-router'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { AUTH_MODE } from '../../config'
import ApiKeyInput from './ApiKeyInput.vue'

const auth = useAuthStore()
const session = useSessionStore()
const router = useRouter()
const { isPhone } = useBreakpoint()
const account = ref<HTMLDetailsElement>()
function closeAccount(restoreFocus = false) {
  if (!account.value?.open) return
  account.value.open = false
  if (restoreFocus) account.value.querySelector('summary')?.focus()
}
function closeOutside(event: Event) {
  if (event.target instanceof Node && !account.value?.contains(event.target)) closeAccount()
}
onMounted(() => {
  document.addEventListener('pointerdown', closeOutside)
  document.addEventListener('focusin', closeOutside)
})
onUnmounted(() => {
  document.removeEventListener('pointerdown', closeOutside)
  document.removeEventListener('focusin', closeOutside)
})

/**
 * 是否展示 api-key 直连入口（#2）：纯 oidc 模式隐藏——Casdoor 是唯一凭证，client.ts 只发 Bearer，
 * 此时填 api-key 既无处可发又造成身份混淆。apikey/dual 保留（dual 下 api-key 是 Casdoor 兜底）。
 */
const showApiKeyUi = computed(() => AUTH_MODE !== 'oidc')

/** 凭证模式徽章：Bearer（账号会话）/ API Key（直连覆盖）/ 未登录；颜色不单独表意，附图标+文字。 */
const credBadge = computed(() => {
  switch (session.credentialMode) {
    case 'bearer':
      return { icon: '🅑', label: 'Bearer', tone: 'bearer' }
    case 'api-key':
      return { icon: '🔑', label: 'API Key', tone: 'apikey' }
    default:
      return { icon: '—', label: '未登录', tone: 'none' }
  }
})

async function doLogout(): Promise<void> {
  // 本地敏感态清理（api-key + history）已下沉进 auth.logout()（#12），所有登出入口一致。
  // oidc 模式 auth.logout() 会整页跳 Casdoor end_session（不回此处）；legacy 则本地清态后跳登录页。
  await auth.logout()
  void router.push({ name: 'login' })
}
</script>

<template>
  <div class="authctl">
    <template v-if="auth.isAuthenticated">
      <!-- 身份 chip 三段：用户名 · 租户 · 凭证模式 -->
      <span v-if="!isPhone" class="authctl__user" :title="`${auth.username} · 租户 ${auth.user?.tenant ?? ''}`">
        <span aria-hidden="true">👤</span>
        <span class="authctl__name">{{ auth.username }}</span>
        <template v-if="auth.user?.tenant">
          <span class="authctl__sep" aria-hidden="true">·</span>
          <span class="authctl__tenant">{{ auth.user.tenant }}</span>
        </template>
        <span
          class="authctl__cred"
          :data-tone="credBadge.tone"
          :title="`凭证模式：${credBadge.label}`"
        >
          <span aria-hidden="true">{{ credBadge.icon }}</span>{{ credBadge.label }}
        </span>
      </span>

      <details v-if="showApiKeyUi || isPhone" ref="account" class="authctl__adv" @keydown.esc.stop="closeAccount(true)">
        <summary class="authctl__advbtn" :title="isPhone ? '查看当前账号与租户' : '高级：直连 API Key'">
          {{ isPhone ? '账号' : '高级' }}
        </summary>
        <div class="authctl__panel">
          <template v-if="isPhone">
            <strong>{{ auth.username }}</strong>
            <span v-if="auth.user?.tenant">租户 {{ auth.user.tenant }}</span>
            <span>当前凭证 {{ credBadge.label }}</span>
          </template>
          <template v-if="showApiKeyUi">
            <p class="authctl__hint">{{ AUTH_MODE === 'dual' ? '单点登录优先，未登录时才使用 API Key。' : '填写 X-Api-Key 后将覆盖登录会话。' }}</p>
            <ApiKeyInput />
          </template>
        </div>
      </details>

      <button type="button" class="authctl__btn" @click="doLogout">登出</button>

      <!-- API Key 覆盖登录会话：高对比警告 + 一键清除。 -->
      <div
        v-if="session.apiKeyOverridesBearer"
        class="authctl__warn"
        role="status"
        aria-live="polite"
      >
        <span class="authctl__warn-text">
          <span aria-hidden="true">⚠</span>
          能力请求将用 API Key，账号权限预判暂停（以服务端结果为准）。
        </span>
        <button type="button" class="authctl__warn-clear" @click="session.clearApiKey()">
          清除 Key
        </button>
      </div>
    </template>

    <template v-else>
      <RouterLink class="authctl__btn authctl__btn--primary" :to="{ name: 'login' }">登录</RouterLink>
      <details v-if="showApiKeyUi" ref="account" class="authctl__adv" @keydown.esc.stop="closeAccount(true)">
        <summary class="authctl__advbtn" title="高级：直连 API Key">API Key</summary>
        <div class="authctl__panel">
          <p class="authctl__hint">未登录也可用 X-Api-Key 直连（老流程）。</p>
          <ApiKeyInput />
        </div>
      </details>
    </template>
  </div>
</template>

<style scoped>
.authctl {
  position: relative;
  display: flex;
  align-items: center;
  gap: var(--unit-6);
}
.authctl__user {
  display: inline-flex;
  align-items: center;
  gap: var(--unit-6);
  padding: var(--unit-6) var(--unit-10);
  font-size: var(--fs-sm);
  color: var(--text);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
}
.authctl__name {
  font-weight: var(--fw-medium);
}
.authctl__sep {
  color: var(--text-subtle);
}
.authctl__tenant {
  color: var(--text-muted);
}
/* 凭证模式子徽章：随模式着色（图标+文字双标，AA） */
.authctl__cred {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
  margin-left: var(--unit-2);
  padding: var(--unit-2) var(--space-2);
  font-size: var(--fs-xs);
  font-weight: var(--fw-medium);
  border-radius: var(--radius-pill);
}
.authctl__cred[data-tone='bearer'] {
  color: var(--success);
  background: var(--success-soft);
  border: 1px solid var(--success-border);
}
.authctl__cred[data-tone='apikey'] {
  color: var(--warning);
  background: var(--warning-soft);
  border: 1px solid var(--warning-border);
}
.authctl__cred[data-tone='none'] {
  color: var(--neutral);
  background: var(--neutral-soft);
  border: 1px solid var(--neutral-border);
}
.authctl__btn {
  padding: var(--unit-6) var(--unit-10);
  font-size: var(--fs-sm);
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  cursor: pointer;
  text-decoration: none;
}
.authctl__btn:hover {
  color: var(--text);
  background: var(--surface-3);
}
.authctl__btn--primary {
  color: var(--primary-fg);
  background: var(--primary);
  border-color: var(--primary);
}
.authctl__adv {
  position: relative;
}
.authctl__advbtn {
  list-style: none;
  padding: var(--unit-6) var(--unit-10);
  font-size: var(--fs-sm);
  color: var(--text-muted);
  background: var(--surface-2);
  border: 1px solid var(--border);
  border-radius: var(--radius);
  cursor: pointer;
  user-select: none;
}
.authctl__advbtn::-webkit-details-marker {
  display: none;
}
.authctl__panel {
  position: absolute;
  right: 0;
  top: calc(100% + var(--unit-6));
  z-index: calc(var(--z-popover) + 1);
  overflow-wrap: anywhere;
  max-height: calc(100dvh - var(--header-h) - var(--space-4));
  overflow-y: auto;
  width: var(--popover-max);
  max-width: 80vw;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: var(--space-3);
  background: var(--surface);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius);
  box-shadow: var(--shadow-lg);
}
.authctl__hint {
  font-size: var(--fs-xs);
  color: var(--text-subtle);
}
/* API Key 覆盖警告条：高对比 warning，落于身份区下方（popover 层，不挤压顶栏布局） */
.authctl__warn {
  position: absolute;
  right: 0;
  top: calc(100% + var(--unit-6));
  z-index: var(--z-popover);
  display: flex;
  align-items: center;
  gap: var(--space-2);
  width: var(--panel-max);
  max-width: 86vw;
  padding: var(--space-2) var(--space-3);
  font-size: var(--fs-xs);
  line-height: 1.5;
  color: var(--warning);
  background: var(--warning-soft);
  border: 1px solid var(--warning-border);
  border-radius: var(--radius);
  box-shadow: var(--shadow-lg);
}
.authctl__warn-text {
  flex: 1;
  min-width: 0;
}
.authctl__warn-clear {
  flex-shrink: 0;
  padding: var(--space-1) var(--unit-10);
  font-size: var(--fs-xs);
  font-weight: var(--fw-medium);
  color: var(--danger);
  background: var(--surface);
  border: 1px solid var(--danger-border);
  border-radius: var(--radius-sm);
  cursor: pointer;
}
.authctl__warn-clear:hover {
  background: var(--danger-soft);
}

/* 窄屏在账号面板里完整展示身份，顶栏为每个相邻操作预留触控空间。 */
@media (max-width: 640px) {
  .authctl { white-space: nowrap; }
  .authctl__panel,
  .authctl__warn {
    position: fixed;
    top: calc(var(--header-h) + var(--space-1));
    right: var(--page-px);
    white-space: normal;
    max-width: calc(100vw - 2 * var(--page-px));
  }
}
</style>
