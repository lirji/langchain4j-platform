<script setup lang="ts">
import { guardFormEnter } from '../../utils/keyboard'
import { useAuthFeedback } from './useAuthFeedback'
import WorkspaceCover from './WorkspaceCover.vue'
import Brand from '../../components/common/Brand.vue'
import { computed, nextTick, onMounted, ref } from 'vue'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '../../stores/auth'
import { useCatalogStore } from '../../stores/catalog'
import { ApiError, humanizeError } from '../../api/errors'
import { authLink, sanitizeInternalPath } from '../../auth/redirect'
import { validateTenantSelection } from '../../auth/tenantSelection'
import { AUTH_MODE, CASDOOR_TENANTS, DEMO_LOGIN_ENABLED, OIDC_ENABLED } from '../../config'
import { resolvePortalLaunch } from './portalLaunch'

const auth = useAuthStore()
const catalog = useCatalogStore()
const router = useRouter()
const route = useRoute()

const tenant = ref(CASDOOR_TENANTS.length === 1 ? CASDOOR_TENANTS[0] : '') // 方案C：登录前选/输租户(=Casdoor org)，用 shared app 的 <base>-org-<tenant> 客户端
const username = ref('')
const password = ref('')
const passwordEl = ref<HTMLInputElement | null>(null)
const showPassword = ref(false)
const submitting = ref(false)
const pending = ref<string | null>(null) // 正在一键登录的演示账号
const { errorMsg, errorEl, reportError } = useAuthFeedback()
const casdoorBusy = ref(false) // 正在跳转 Casdoor

const busy = computed(() => submitting.value || pending.value !== null)
const hasOidcTenants = computed(() => CASDOOR_TENANTS.length > 0)

/**
 * 是否展示账号密码表单：仅 apikey 模式（legacy 会话驱动）显示。
 * oidc **与 dual** 均隐藏——dual 下 store 的会话生命周期（bootstrap/refresh/logout）已由 OIDC 驱动接管，
 * 账密登录建立的 legacy 会话无法被 OIDC 续期，展示它会造成"登进去却续不上"的割裂（#1）。dual 只兜底 api-key。
 */
const showLegacyForm = computed(() => AUTH_MODE === 'apikey')

/** 跳 Casdoor OIDC 登录：returnTo 经 state 随 IdP 往返，回调后还原。成功则整页跳转、不回此处。 */
async function casdoorLogin(): Promise<void> {
  if (casdoorBusy.value) return
  errorMsg.value = ''
  if (!hasOidcTenants.value) {
    reportError('当前未配置可用租户，请联系管理员')
    return
  }

  let allowedTenant: string
  try {
    allowedTenant = validateTenantSelection(tenant.value, CASDOOR_TENANTS)
  } catch (e) {
    reportError(loginErrorText(e))
    return
  }

  casdoorBusy.value = true
  try {
    await auth.startOidcLogin(allowedTenant, sanitizeInternalPath(route.query.redirect) ?? '/')
  } catch (e) {
    casdoorBusy.value = false
    reportError(loginErrorText(e))
  }
}

// 只有目标站校验通过的 portal 参数才自动发起。普通 /login 和非法参数完全保持原交互。
onMounted(() => {
  if (!OIDC_ENABLED) return
  const launch = resolvePortalLaunch(route.query)
  if (!launch) return
  tenant.value = launch.tenant

  if (!hasOidcTenants.value) {
    reportError('当前未配置可用租户，请联系管理员')
    return
  }

  let allowedTenant: string
  try {
    allowedTenant = validateTenantSelection(launch.tenant, CASDOOR_TENANTS)
  } catch (e) {
    reportError(loginErrorText(e))
    return
  }

  casdoorBusy.value = true
  void auth.startOidcLogin(allowedTenant, launch.returnTo).catch((e: unknown) => {
    casdoorBusy.value = false
    reportError(loginErrorText(e))
  })
})

/**
 * 一键登录口令：仅从构建期注入的 VITE_DEMO_PASSWORD 读取——源码绝不内置任何明文口令。
 * 为空（生产默认）时优雅降级：演示账号仅预填用户名并聚焦密码框，由用户手动输入。
 */
const DEMO_PASSWORD: string = import.meta.env.VITE_DEMO_PASSWORD ?? ''
/** 是否显示"去注册"入口：仅当后端 public-config 明确开放注册时（fail-closed）。 */
const showRegister = computed(() => auth.publicConfig?.registrationEnabled === true)

const DEMO = [
  { username: 'alice', icon: '👑', label: '全权限', tenant: 'acme', desc: '全部能力 · chat/rag/agent/…', color: 'linear-gradient(135deg,#2d6cdf,#4f6ff0)' },
  { username: 'bob', icon: '💬', label: '只读对话', tenant: 'globex', desc: '仅对话 chat', color: 'linear-gradient(135deg,#06b6d4,#22d3ee)' },
  { username: 'analyst-a', icon: '📊', label: '数据分析', tenant: 'tenantA', desc: '对话 + 数据分析', color: 'linear-gradient(135deg,#7c3aed,#a855f7)' },
]


/** 优先展示后端人话 message（用户名或密码错误 / 账号禁用 / 登录过于频繁），否则退回通用翻译。 */
function loginErrorText(e: unknown): string {
  if (e instanceof ApiError && e.body && typeof e.body === 'object') {
    const msg = (e.body as Record<string, unknown>).message
    if (typeof msg === 'string' && msg.trim()) return msg
  }
  return humanizeError(e)
}

async function doLogin(u: string, p: string): Promise<void> {
  errorMsg.value = ''
  await auth.login(u, p)
  void catalog.refreshLive() // 登录后触发一次 live discovery（best-effort）
  const redirect = sanitizeInternalPath(route.query.redirect) ?? '/'
  await router.replace(redirect)
}

async function submit(): Promise<void> {
  if (busy.value) return
  errorMsg.value = ''
  if (!username.value.trim() || !password.value) {
    reportError('请输入用户名和密码。')
    return
  }
  submitting.value = true
  try {
    await doLogin(username.value, password.value)
  } catch (e) {
    reportError(loginErrorText(e))
  } finally {
    submitting.value = false
  }
}

async function demoLogin(u: string): Promise<void> {
  if (busy.value) return
  errorMsg.value = ''
  username.value = u
  // 无注入口令（生产默认）→ 优雅降级：仅预填用户名并聚焦密码框，由用户手动输入后自行提交。
  if (!DEMO_PASSWORD) {
    await nextTick()
    passwordEl.value?.focus()
    return
  }
  pending.value = u
  try {
    await doLogin(u, DEMO_PASSWORD)
  } catch (e) {
    reportError(loginErrorText(e))
  } finally {
    pending.value = null
  }
}
</script>

<template>
  <div class="lp-root">
    <div class="lp-stage">
      <div class="lp-card">
        <!-- 品牌区（宽屏）-->
        <WorkspaceCover />

        <!-- 表单区 -->
        <section class="lp-form">
          <div class="lp-compact-head"><Brand /></div>
          <h1 class="lp-title">登录</h1>
          <p class="lp-subtitle">{{ OIDC_ENABLED ? '确认组织后，前往 Casdoor 完成身份验证。' : '登录后查看你的应用、知识库与任务。' }}</p>

          <!-- Casdoor OIDC 登录（oidc/dual 模式）：先选租户(org)，再整页跳转 IdP（方案C shared app）。 -->
          <form v-if="OIDC_ENABLED" class="lp-oidc" @keydown.enter="guardFormEnter" @submit.prevent="casdoorLogin">
            <label for="login-tenant" class="lp-label">租户 / 组织名</label>
            <div class="lp-input-wrap">
              <input
                id="login-tenant"
                v-model="tenant"
                class="lp-input"
                type="text"
                autocomplete="organization"
                placeholder="租户 / 组织名（如 acme）"
                :disabled="casdoorBusy || !hasOidcTenants"
                :list="CASDOOR_TENANTS.length > 1 ? 'tenant-options' : undefined"
                :aria-describedby="hasOidcTenants ? 'login-tenant-help' : undefined"
                :aria-invalid="errorMsg && !CASDOOR_TENANTS.includes(tenant.trim()) ? true : undefined"
                spellcheck="false"
                @input="errorMsg = ''"
              />
            </div>
            <datalist v-if="CASDOOR_TENANTS.length > 1" id="tenant-options">
              <option v-for="org in CASDOOR_TENANTS" :key="org" :value="org" />
            </datalist>
            <p v-if="hasOidcTenants" id="login-tenant-help" class="lp-tenant-help">
              当前可用租户：{{ CASDOOR_TENANTS.join('、') }}
            </p>
            <div v-if="!hasOidcTenants" class="lp-error" role="alert">
              <span aria-hidden="true">⚠️</span><span>当前未配置可用租户，请联系管理员</span>
            </div>
            <button
              type="submit"
              class="lp-btn lp-btn--casdoor"
              :disabled="casdoorBusy || !hasOidcTenants"
            >
              <span v-if="casdoorBusy" class="lp-spin" aria-hidden="true" />
              {{ casdoorBusy ? '正在跳转 Casdoor…' : '用 Casdoor 登录' }}
            </button>
          </form>
          <div v-if="OIDC_ENABLED && showLegacyForm" class="lp-divider"><span>或用账号密码登录</span></div>

          <div v-if="errorMsg" ref="errorEl" class="lp-error" role="alert" tabindex="-1">
            <span aria-hidden="true">⚠️</span><span>{{ errorMsg }}</span>
          </div>

          <form v-if="showLegacyForm" class="lp-fields" @keydown.enter="guardFormEnter" @submit.prevent="submit">
            <div class="lp-field">
              <label class="lp-label" for="login-username">用户名</label>
              <div class="lp-input-wrap">

                <input
                  id="login-username"
                  v-model="username"
                  class="lp-input"
                  type="text"
                  autocomplete="username"
                  spellcheck="false"
                  :disabled="busy"
                  placeholder="如 alice"
                />
              </div>
            </div>

            <div class="lp-field">
              <label class="lp-label" for="login-password">密码</label>
              <div class="lp-input-wrap">

                <input
                  id="login-password"
                  ref="passwordEl"
                  v-model="password"
                  class="lp-input lp-input--pw"
                  :type="showPassword ? 'text' : 'password'"
                  autocomplete="current-password"
                  :disabled="busy"
                  placeholder="密码"
                />
                <button
                  type="button"
                  class="login__pw-toggle"
                  :aria-label="showPassword ? '隐藏密码' : '显示密码'"
                  @click="showPassword = !showPassword"
                >
                  {{ showPassword ? '隐藏' : '显示' }}
                </button>
              </div>
            </div>

            <button type="submit" class="lp-btn" :disabled="busy">
              <span v-if="submitting" class="lp-spin" aria-hidden="true" />
              {{ submitting ? '登录中…' : '登 录' }}
            </button>
          </form>

          <!-- 演示账号卡：仅 legacy 表单可见 + DEMO_LOGIN_ENABLED 时渲染；口令由部署注入，源码不内置明文。 -->
          <template v-if="showLegacyForm && DEMO_LOGIN_ENABLED">
            <div class="lp-divider"><span>或用演示账号快速登录</span></div>

            <div class="lp-demos">
              <button
                v-for="u in DEMO"
                :key="u.username"
                type="button"
                class="lp-demo"
                :disabled="busy"
                :style="{ opacity: pending && pending !== u.username ? 0.45 : 1 }"
                aria-description="使用演示账号登录"
                @click="demoLogin(u.username)"
              >
                <span aria-hidden="true" class="lp-avatar" :style="{ background: u.color }">
                  {{ pending === u.username ? '⏳' : u.icon }}
                </span>
                <span class="lp-demo-main">
                  <span class="lp-demo-name">
                    {{ u.username }}
                    <span class="lp-tag">{{ u.label }}</span>
                  </span>
                  <span class="lp-demo-desc">{{ u.desc }} · 租户 {{ u.tenant }}</span>
                </span>
                <span class="lp-arrow" aria-hidden="true">›</span>
              </button>
            </div>

            <p class="lp-foot-note">
              {{
                DEMO_PASSWORD
                  ? '点击任意演示账号即可快速登录（口令由部署注入）。'
                  : '点击演示账号将预填用户名，请手动输入密码后登录。'
              }}
            </p>
          </template>

          <p v-if="showLegacyForm && showRegister" class="lp-reg">
            还没有账号？<RouterLink class="lp-reg-link" :to="authLink('register', route.query.redirect)">去注册</RouterLink>
          </p>
        </section>
      </div>
      <div class="lp-foot">企业内部使用 · 请使用获授权的账号</div>
    </div>
  </div>
</template>

<style scoped>

.lp-root {
  --lp-primary: #2d6cdf;
  --lp-ink: #1e2a44;
  --lp-muted: #5b6b8c;
  --lp-subtle: #8b98b4;
  --lp-line: rgba(45, 108, 223, 0.14);
  position: relative;
  flex: 1;
  min-height: 100vh;
  min-height: 100dvh; /* 移动浏览器地址栏收放不跳动 */
  width: 100%;
  overflow-y: auto;
  display: flex;
  background: linear-gradient(160deg, #eaf1ff 0%, #f2f0ff 46%, #e9fbff 100%);
  color: var(--lp-ink);
  font-feature-settings: 'tnum';
}

/* 极光背景：多枚模糊色团缓慢漂浮 */
.lp-stage {
  position: relative;
  z-index: 1;
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: var(--space-4);
  padding: var(--space-6) var(--unit-20);
}
.lp-card {
  display: flex;
  width: 100%;
  max-width: var(--login-wide);
  border-radius: var(--radius-lg);
  overflow: hidden;
  background: rgba(255, 255, 255, 0.72);
  backdrop-filter: blur(22px) saturate(165%);
  -webkit-backdrop-filter: blur(22px) saturate(165%);
  border: 1px solid rgba(255, 255, 255, 0.65);
  box-shadow:
    0 26px 70px rgba(26, 54, 110, 0.22),
    0 2px 8px rgba(26, 54, 110, 0.08),
    inset 0 1px 0 rgba(255, 255, 255, 0.75);
  animation: lp-rise 0.6s cubic-bezier(0.22, 1, 0.36, 1) both;
}
@keyframes lp-rise {
  from { opacity: 0; transform: translateY(16px) scale(0.985); }
  to { opacity: 1; transform: translateY(0) scale(1); }
}

/* 品牌区 */
.lp-form {
  flex: 1;
  min-width: 0;
  padding: var(--space-8) var(--space-8) var(--unit-36);
  display: flex;
  flex-direction: column;
}
.lp-compact-head { display: none; text-align: center; margin-bottom: var(--space-5); }
.lp-title { font-size: var(--fs-xl); font-weight: 700; color: var(--lp-ink); }
.lp-subtitle { font-size: var(--fs-sm); color: var(--lp-muted); margin-top: var(--space-1); }

.lp-error {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-4);
  padding: var(--unit-10) var(--space-3);
  font-size: var(--fs-sm);
  color: #b42318;
  background: #fef3f2;
  border: 1px solid #fecdca;
  border-radius: var(--radius);
}

.lp-fields { margin-top: var(--unit-20); display: flex; flex-direction: column; gap: var(--space-4); }
.lp-field { display: flex; flex-direction: column; gap: var(--unit-6); }
.lp-label { font-size: var(--fs-xs); font-weight: 600; color: var(--lp-muted); }
.lp-input-wrap { position: relative; display: flex; align-items: center; }
.lp-input-ico {
  position: absolute;
  left: var(--space-3);
  font-size: var(--fs-base);
  opacity: 0.6;
  pointer-events: none;
}
.lp-input {
  width: 100%;
  height: var(--space-8);
  padding: 0 var(--space-4) 0 var(--unit-40);
  font-size: var(--fs-base);
  color: var(--lp-ink);
  background: rgba(255, 255, 255, 0.62);
  border: 1px solid rgba(45, 108, 223, 0.16);
  border-radius: var(--radius);
  transition: border-color 0.2s ease, background 0.2s ease, box-shadow 0.2s ease;
}
.lp-input::placeholder { color: var(--lp-subtle); }
.lp-input--pw { padding-right: var(--nav-touch-min); }
.lp-input:hover { border-color: rgba(45, 108, 223, 0.45); background: rgba(255, 255, 255, 0.85); }
.lp-input:focus {
  outline: none;
  border-color: var(--lp-primary);
  background: #fff;
  box-shadow: 0 0 0 3px rgba(45, 108, 223, 0.16);
}
.lp-tenant-help {
  margin: var(--space-2) 0 0;
  color: var(--lp-muted);
  font-size: var(--fs-xs);
  line-height: 1.5;
}
.login__pw-toggle {
  position: absolute;
  right: var(--space-2);
  padding: var(--space-1) var(--space-2);
  background: transparent;
  border: none;
  cursor: pointer;
  font-size: var(--fs-md);
  line-height: 1;
  opacity: 0.75;
}
.login__pw-toggle:hover { opacity: 1; }

.lp-btn {
  height: var(--space-8);
  margin-top: var(--space-1);
  border: none;
  border-radius: var(--radius);
  color: #fff;
  font-size: var(--fs-md);
  font-weight: 600;
  letter-spacing: 2px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: var(--space-2);
  background-image: linear-gradient(120deg, #2d6cdf 0%, #4f6ff0 46%, #21a9e0 100%);
  background-size: 170% 170%;
  background-position: 0% 50%;
  box-shadow: 0 10px 24px rgba(45, 108, 223, 0.32);
  transition: background-position 0.5s ease, box-shadow 0.25s ease, transform 0.15s ease;
}
.lp-btn:not(:disabled):hover {
  background-position: 100% 50%;
  box-shadow: 0 14px 32px rgba(45, 108, 223, 0.44);
  transform: translateY(-1px);
}
.lp-btn:not(:disabled):active { transform: translateY(0); }
.lp-btn:disabled { cursor: not-allowed; opacity: 0.75; }
/* Casdoor 登录按钮：紧随副标题，留出间距（复用 .lp-btn 渐变样式）。 */
.lp-btn--casdoor { margin-top: var(--unit-20); }
.lp-spin {
  width: var(--space-4); height: var(--space-4);
  border: 2px solid rgba(255, 255, 255, 0.45);
  border-top-color: #fff;
  border-radius: 50%;
  animation: lp-rotate 0.7s linear infinite;
}
@keyframes lp-rotate { to { transform: rotate(360deg); } }

.lp-divider {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  margin: var(--unit-20) 0;
  color: var(--lp-subtle);
  font-size: var(--fs-xs);
}
.lp-divider::before,
.lp-divider::after {
  content: '';
  flex: 1;
  height: var(--hairline);
  background: var(--lp-line);
}

.lp-demos { display: flex; flex-direction: column; gap: var(--unit-10); }
.lp-demo {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  padding: var(--unit-10) var(--space-3);
  border: 1px solid rgba(45, 108, 223, 0.13);
  border-radius: var(--radius-lg);
  background: rgba(255, 255, 255, 0.5);
  cursor: pointer;
  text-align: left;
  transition: transform 0.18s ease, border-color 0.18s ease, background 0.18s ease, box-shadow 0.18s ease;
}
.lp-demo:not(:disabled):hover {
  border-color: rgba(45, 108, 223, 0.5);
  background: rgba(255, 255, 255, 0.92);
  box-shadow: 0 8px 20px rgba(45, 108, 223, 0.16);
  transform: translateY(-1px);
}
.lp-demo:not(:disabled):hover .lp-arrow { transform: translateX(3px); color: var(--lp-primary); }
.lp-demo:disabled { cursor: not-allowed; }
.lp-avatar {
  width: var(--unit-36); height: var(--unit-36); border-radius: 50%;
  display: inline-flex; align-items: center; justify-content: center;
  font-size: var(--type-touch); color: #fff; flex: 0 0 auto;
  box-shadow: 0 2px 6px rgba(26, 54, 110, 0.2);
}
.lp-demo-main { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: var(--unit-2); }
.lp-demo-name { font-size: var(--fs-base); font-weight: 600; color: var(--lp-ink); display: flex; align-items: center; gap: var(--space-2); }
.lp-tag { font-size: var(--fs-xs); font-weight: 600; padding: var(--unit-2) var(--space-2); border-radius: var(--radius-pill); }
.lp-demo-desc { font-size: var(--fs-xs); color: var(--lp-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.lp-arrow { color: var(--lp-subtle); font-size: var(--fs-lg); flex: 0 0 auto; transition: transform 0.18s ease, color 0.18s ease; }

.lp-foot-note { font-size: var(--fs-xs); color: var(--lp-subtle); margin-top: var(--space-4); }
.lp-reg { font-size: var(--fs-sm); color: var(--lp-muted); margin-top: var(--space-4); text-align: center; }
.lp-reg-link { color: var(--lp-primary); font-weight: 600; }
.lp-reg-link:hover { text-decoration: underline; }
.lp-foot { font-size: var(--fs-xs); color: rgba(30, 50, 90, 0.5); }

/* 窄屏：收起品牌区，表单卡片自带紧凑品牌头（canonical 1023，与主控制台抽屉断点对齐） */
@media (max-width: 1023px) {
  .lp-form { padding: var(--space-6) var(--space-5) var(--unit-28); }
  /* 演示账号描述改可换行，避免窄屏截断 */
  .lp-demo-desc { white-space: normal; }
}
/* 触屏 16px 防 iOS 聚焦缩放 */
@media (pointer: coarse) {
  .lp-input { font-size: var(--type-touch); }
}

@media (prefers-reduced-motion: reduce) {
  .lp-card, .lp-spin { animation: none !important; }
  .lp-demo, .lp-arrow, .lp-btn, .lp-input { transition: none !important; }
}
</style>
