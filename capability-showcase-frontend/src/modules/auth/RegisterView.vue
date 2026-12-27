<script setup lang="ts">
import { guardFormEnter } from '../../utils/keyboard'
import { useAuthFeedback } from './useAuthFeedback'
import WorkspaceCover from './WorkspaceCover.vue'
import Brand from '../../components/common/Brand.vue'
/**
 * 自助注册页 /register（成功即登录）。
 *
 * 运行时门禁：仅当 auth.publicConfig.registrationEnabled===true 才可用（守卫已挡；此处再兜底提示）。
 * 字段仅 username / password / 确认密码——**不暴露 tenant / role 选择**（由后端规则引擎按用户名域名推导）。
 * 密码策略（min/max）来自 publicConfig，实时校验、提交前暴露错误。复用 LoginView 的工作台视觉体系。
 */
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '../../stores/auth'
import { ApiError, humanizeError } from '../../api/errors'

import { authLink, sanitizeInternalPath } from '../../auth/redirect'

const route = useRoute()
const backToLogin = computed(() => authLink('login', route.query.redirect))
const auth = useAuthStore()
const router = useRouter()

const username = ref('')
const password = ref('')
const confirm = ref('')
const showPassword = ref(false)
const submitting = ref(false)
const { errorMsg, errorEl, reportError } = useAuthFeedback()

/** 注册是否开放（未探测 / 关闭均视为不可用，fail-closed）。 */
const registrationEnabled = computed(() => auth.publicConfig?.registrationEnabled === true)
const passwordMin = computed(() => auth.publicConfig?.passwordMinLength ?? 8)
const passwordMax = computed(() => auth.publicConfig?.passwordMaxLength ?? 64)
const passwordRule = computed(() => `密码需 ${passwordMin.value}–${passwordMax.value} 位`)


/** 优先展示后端人话 message（用户名已占用 / 注册未开放 / 频率限制），否则回落通用翻译。 */
function registerErrorText(e: unknown): string {
  if (e instanceof ApiError && e.body && typeof e.body === 'object') {
    const msg = (e.body as Record<string, unknown>).message
    if (typeof msg === 'string' && msg.trim()) return msg
  }
  return humanizeError(e)
}

async function submit(): Promise<void> {
  if (submitting.value || !registrationEnabled.value) return
  errorMsg.value = ''
  const u = username.value.trim()
  if (!u) {
    reportError('请输入用户名。')
    return
  }
  if (password.value.length < passwordMin.value || password.value.length > passwordMax.value) {
    reportError(`${passwordRule.value}。`)
    return
  }
  if (password.value !== confirm.value) {
    reportError('两次输入的密码不一致。')
    return
  }
  submitting.value = true
  try {
    await auth.register(u, password.value)
    await router.replace(sanitizeInternalPath(route.query.redirect) ?? '/')
  } catch (e) {
    reportError(registerErrorText(e))
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="lp-root">
    <div class="lp-stage">
      <div class="lp-card">
        <WorkspaceCover />

        <section class="lp-form">
          <div class="lp-compact-head"><Brand /></div>
          <h1 class="lp-title">创建账号</h1>
          <p class="lp-subtitle">注册成功后将自动登录工作台。</p>

          <!-- 注册未开放兜底（守卫外的双保险） -->
          <div v-if="!registrationEnabled" class="lp-closed">
            <p class="lp-closed-title">注册当前未开放</p>
            <p class="lp-closed-desc">平台未启用自助注册，请联系管理员开通账号。</p>
            <RouterLink :to="backToLogin" class="lp-back-link">返回登录</RouterLink>
          </div>

          <template v-else>
            <div v-if="errorMsg" ref="errorEl" class="lp-error" role="alert" tabindex="-1">
              <span aria-hidden="true">⚠️</span><span>{{ errorMsg }}</span>
            </div>

            <form class="lp-fields" @keydown.enter="guardFormEnter" @submit.prevent="submit">
              <div class="lp-field">
                <label class="lp-label" for="reg-username">用户名</label>
                <div class="lp-input-wrap">

                  <input
                    id="reg-username"
                    v-model="username"
                    class="lp-input"
                    type="text"
                    autocomplete="username"
                    spellcheck="false"
                    :disabled="submitting"
                    placeholder="设置用户名"
                  />
                </div>
              </div>

              <div class="lp-field">
                <label class="lp-label" for="reg-password">密码</label>
                <div class="lp-input-wrap">

                  <input
                    id="reg-password" aria-describedby="password-rule"
                    v-model="password"
                    class="lp-input lp-input--pw"
                    :type="showPassword ? 'text' : 'password'"
                    autocomplete="new-password"
                    :disabled="submitting"
                    placeholder="设置密码"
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

              <div class="lp-field">
                <label class="lp-label" for="reg-confirm">确认密码</label>
                <div class="lp-input-wrap">

                  <input
                    id="reg-confirm" aria-describedby="password-rule"
                    v-model="confirm"
                    class="lp-input lp-input--pw"
                    :type="showPassword ? 'text' : 'password'"
                    autocomplete="new-password"
                    :disabled="submitting"
                    placeholder="再次输入密码"
                  />
                </div>
              </div>

              <p id="password-rule" class="lp-rule" role="note">{{ passwordRule }}（来自服务端策略）</p>

              <button type="submit" class="lp-btn" :disabled="submitting">
                <span v-if="submitting" class="lp-spin" aria-hidden="true" />
                {{ submitting ? '创建中…' : '创 建 账 号' }}
              </button>
            </form>

            <p class="lp-foot-note">
              已有账号？<RouterLink :to="backToLogin" class="lp-back-link">返回登录</RouterLink>
            </p>
          </template>
        </section>
      </div>
      <div class="lp-foot">企业内部使用 · 请使用获授权的账号</div>
    </div>
  </div>
</template>

<style scoped>
/* 自成一体的亮色配色（复用 LoginView 视觉体系，不跟随应用暗色主题）。 */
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
.lp-closed {
  margin-top: var(--space-5);
  padding: var(--unit-20);
  text-align: center;
  border: 1px dashed rgba(45, 108, 223, 0.28);
  border-radius: var(--radius-lg);
  background: rgba(255, 255, 255, 0.5);
}
.lp-closed-title { font-size: var(--fs-md); font-weight: 700; color: var(--lp-ink); }
.lp-closed-desc { font-size: var(--fs-sm); color: var(--lp-muted); margin-top: var(--unit-6); }
.lp-fields { margin-top: var(--unit-20); display: flex; flex-direction: column; gap: var(--space-4); }
.lp-field { display: flex; flex-direction: column; gap: var(--unit-6); }
.lp-label { font-size: var(--fs-xs); font-weight: 600; color: var(--lp-muted); }
.lp-input-wrap { position: relative; display: flex; align-items: center; }
.lp-input-ico { position: absolute; left: var(--space-3); font-size: var(--fs-base); opacity: 0.6; pointer-events: none; }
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
.lp-rule { font-size: var(--fs-xs); color: var(--lp-muted); margin: calc(-1 * var(--unit-2)) 0 0; }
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
.lp-spin {
  width: var(--space-4); height: var(--space-4);
  border: 2px solid rgba(255, 255, 255, 0.45);
  border-top-color: #fff;
  border-radius: 50%;
  animation: lp-rotate 0.7s linear infinite;
}
@keyframes lp-rotate { to { transform: rotate(360deg); } }
.lp-foot-note { font-size: var(--fs-xs); color: var(--lp-subtle); margin-top: var(--space-4); }
.lp-back-link { color: var(--lp-primary); font-weight: 600; text-decoration: none; }
.lp-back-link:hover { text-decoration: underline; }
.lp-foot { font-size: var(--fs-xs); color: rgba(30, 50, 90, 0.5); }

/* canonical 1023，与主控制台抽屉断点对齐 */
@media (max-width: 1023px) {
  .lp-form { padding: var(--space-6) var(--space-5) var(--unit-28); }
}
/* 触屏 16px 防 iOS 聚焦缩放 */
@media (pointer: coarse) {
  .lp-input { font-size: var(--type-touch); }
}
@media (prefers-reduced-motion: reduce) {
  .lp-card, .lp-spin { animation: none !important; }
  .lp-btn, .lp-input { transition: none !important; }
}
</style>
