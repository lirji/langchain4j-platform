<script setup lang="ts">
import { useBreakpoint } from '../../composables/useBreakpoint'
import { useHeaderPanel } from './useHeaderPanel'
import { computed } from 'vue'
import { RouterLink, useRouter } from 'vue-router'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { AUTH_MODE } from '../../config'
import ApiKeyInput from './ApiKeyInput.vue'

const { root, trigger, opened, toggle, dismiss, escape } = useHeaderPanel()
const { isPhone } = useBreakpoint()
const auth = useAuthStore()
const accountPanel = computed(() => auth.isAuthenticated && isPhone.value)
const session = useSessionStore()
const router = useRouter()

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
function clearOverride() {
  session.clearApiKey()
  trigger.value?.focus({ preventScroll: true })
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
    </template>
    <RouterLink v-else class="authctl__btn authctl__btn--primary" :to="{ name: 'login' }">登录</RouterLink>

    <div v-if="showApiKeyUi || accountPanel" ref="root" class="authctl__adv" @keydown.esc="escape">
      <button
        ref="trigger"
        type="button"
        class="authctl__advbtn"
        :aria-expanded="opened"
        :aria-controls="opened ? 'key-options' : undefined"
        :title="accountPanel ? '查看当前账号与租户' : session.hasApiKey ? '已设置 API Key，仅保留在内存中' : '设置直连 API Key'"
        @click="toggle"
      >{{ accountPanel ? '账号' : auth.isAuthenticated ? '高级' : 'API Key' }}</button>
      <div v-if="opened" id="key-options" class="authctl__panel" role="group" :aria-label="accountPanel ? '当前账号与凭证' : 'API Key 设置'">
        <template v-if="accountPanel">
          <strong>{{ auth.username }}</strong>
          <span v-if="auth.user?.tenant">租户 {{ auth.user.tenant }}</span>
          <span>当前凭证 {{ credBadge.label }}</span>
        </template>
        <p v-if="showApiKeyUi" class="authctl__hint">{{ AUTH_MODE === 'dual'
          ? '单点登录优先，未登录时才使用 API Key。'
          : auth.isAuthenticated ? '保存后，能力请求将优先使用 API Key。' : '未登录时可用 API Key 直连。' }}</p>
        <ApiKeyInput v-if="showApiKeyUi" @saved="session.apiKeyOverridesBearer && dismiss()" />
      </div>
    </div>
    <button v-if="auth.isAuthenticated" type="button" class="authctl__btn" @click="doLogout">登出</button>

    <Teleport defer to="#credential-notice">
      <div v-if="session.apiKeyOverridesBearer" class="authctl__warn" role="status">
        <span class="authctl__warn-text">能力请求将用 API Key，账号权限预判暂停（以服务端结果为准）。</span>
        <button type="button" class="authctl__warn-clear" @click="clearOverride">清除 Key</button>
      </div>
    </Teleport>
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
  padding: var(--space-1) var(--unit-10);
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
.authctl__advbtn,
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
.authctl__advbtn:hover,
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
.authctl__advbtn[aria-expanded='true'] {
  color: var(--primary);
  border-color: var(--primary);
}
.authctl__panel {
  position: absolute;
  right: 0;
  top: calc(100% + var(--unit-6));
  z-index: var(--z-popover);
  width: min(var(--credential-panel-w), calc(100vw - 2 * var(--page-px)));
  max-height: calc(100dvh - var(--header-h) - var(--space-3) - env(safe-area-inset-bottom));
  overflow-y: auto;
  overscroll-behavior: contain;
  overflow-wrap: anywhere;
  scroll-padding-block: var(--space-2);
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
/* 在正文上方占一行，打开其他顶栏面板也能按原来的位置找到清除入口。 */
.authctl__warn {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: var(--space-3);
  padding: var(--space-2) var(--page-px);
  font-size: var(--fs-sm);
  line-height: 1.5;
  color: var(--warning);
  background: var(--warning-soft);
  border-bottom: 1px solid var(--warning-border);
}
.authctl__warn-text {
  min-width: 0;
}
.authctl__warn-clear {
  flex: none;
  min-height: var(--control-h-sm);
  padding: var(--space-1) var(--unit-10);
  font-size: var(--fs-sm);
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
@media (pointer: coarse) {
  .authctl__warn-clear { min-height: var(--nav-touch-min); }
}
@media (max-width: 640px) {
  .authctl { white-space: nowrap; }
  .authctl__panel {
    position: fixed;
    top: calc(var(--header-h) + var(--space-1));
    right: var(--page-px);
    white-space: normal;
  }
}
</style>
