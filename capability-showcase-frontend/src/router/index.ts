import {
  createRouter,
  createWebHistory,
  type RouteLocationNormalized,
  type RouteLocationRaw,
  type RouteRecordRaw,
} from 'vue-router'
import LoginView from '../modules/auth/LoginView.vue'
import { REQUIRE_LOGIN, CASDOOR_REDIRECT_PATH } from '../config'
import { useAuthStore } from '../stores/auth'
import { authLink, sanitizeInternalPath } from '../auth/redirect'

declare module 'vue-router' {
  interface RouteMeta {
    /** 既有：公开全屏页（登录/注册），不套 header/侧栏/目录门禁。 */
    public?: boolean
    /** 该路由不依赖能力目录加载（register/callback 用），catalog 失败也能打开。 */
    bypassCatalog?: boolean
  }
}

// 业务首页无需预载开发者工具和全部调试面板。
const ModuleHost = () => import('../modules/ModuleHost.vue')
const routes: RouteRecordRaw[] = [
  { path: "/memories", name: "memories", component: () => import("../modules/chat/MemoryCenter.vue") },
  { path: '/login', name: 'login', component: LoginView, meta: { public: true, title: '登录' } },
  {
    path: '/register',
    name: 'register',
    component: () => import('../modules/auth/RegisterView.vue'),
    meta: { public: true, bypassCatalog: true, title: '注册' },
  },
  {
    // Casdoor OIDC 顶层重定向回调（阶段④）。路径取自 CASDOOR_REDIRECT_PATH（与 oidc.ts 的 redirect_uri
    // 同源，改 env 二者一起移动，不写死 /callback）。public+bypassCatalog：豁免登录守卫、不依赖目录，
    // 否则未登录访问回调页会被守卫跳 /login 造成死循环。
    path: `/${CASDOOR_REDIRECT_PATH}`,
    name: 'callback',
    component: () => import('../modules/auth/CallbackView.vue'),
    meta: { public: true, bypassCatalog: true, title: '登录回调' },
  },
  { path: '/', name: 'overview', component: () => import('../modules/work/Home.vue') },
  { path: '/developer', name: 'developer', component: () => import('../modules/OverviewView.vue'), meta: { title: '开发者中心' } },
  { path: '/work/readiness', component: () => import('../modules/work/Readiness.vue'), meta: { title: '接入与运行检查' } },
  { path: '/work/history', props:route=>({id:typeof route.query.id==='string'?route.query.id:'',reviewed:route.query.handled==='true',position:Number(route.query.offset)}), component: () => import('../modules/work/History.vue'), meta: { title: '流程记录' } },
  { path: '/work/libraries', component: () => import('../modules/work/Libraries.vue'), meta: { title: '知识库管理' } },
  { path: '/work/models', props: {kind:'route',title:'模型路由'}, component: () => import('../modules/work/Studio.vue'), meta: { title: '模型路由' } },
  { path: '/work/studio', props: {kind:'agent',title:'智能体配置'}, component: () => import('../modules/work/Studio.vue'), meta: { title: '智能体配置' } },
  { path: '/work/operations', component: () => import('../modules/work/Governance.vue'), meta: { title: '运营与审计' } },
  { path: '/work/prompts', props: {kind:'prompt',title:'Prompt 中心'}, component: () => import('../modules/work/Studio.vue'), meta: { title: 'Prompt 中心' } },
  { path: '/work/applications', props: {kind:'app',title:'应用发布'}, component: () => import('../modules/work/Studio.vue'), meta: { title: '应用发布' } },
  { path: '/work/plugins', component: () => import('../modules/work/Plugins.vue'), meta: { title: '插件市场' } },
  { path: '/work/notifications', component: () => import('../modules/work/Notifications.vue'), meta: { title: '通知中心' } },
  { path: '/work/agents', component: () => import('../modules/work/Agents.vue'), meta: { title: '我的智能体' } },
  { path: '/work/tasks', component: () => import('../modules/work/Tasks.vue'), meta: { title: '我的任务' } },
  { path: '/work/approvals', component: () => import('../modules/workflow/WorkflowDeskView.vue'),
    props: route => ({ moduleId:'workflow', inboxOnly:true, initialId:typeof route.query.id === 'string' ? route.query.id : '' }),
    meta: { title: '审批待办' } },
  ...Object.entries({ sources:'数据源同步', review:'知识审核与发布', quality:'质量评测' }).map(([panel,title]) => ({
    path: '/work/' + panel, component: () => import('../modules/work/Knowledge.vue'), props:{ panel }, meta:{ title },
  })),
  { path: '/work/access', component: () => import('../modules/work/Access.vue'), meta: { title: '账号与权限' } },
  { path: '/work/usage', component: () => import('../modules/work/Usage.vue'), meta: { title: '用量与费用' } },
  { path: '/m/:moduleId', name: 'module', component: ModuleHost, props: true },
  {
    path: '/m/:moduleId/:capId',
    name: 'capability',
    component: ModuleHost,
    props: true,
  },
  { path: '/:pathMatch(.*)*', redirect: '/' },
]

/** 校验 redirect 只能是站内绝对路径，挡开放重定向（`//evil.com`、`http://…`）。 */
export const sanitizeRedirect = sanitizeInternalPath

/**
 * 纯函数守卫裁决（便于单测，不依赖真实 router）：
 * - 未强制登录 → 一律放行（回滚/纯 api-key 模式）。
 * - 已登录访问 /login → 回原深链或首页。
 * - 未登录访问受保护路由 → 跳 /login 并带 redirect。
 */
export function resolveAuthNavigation(
  to: Pick<RouteLocationNormalized, 'name' | 'fullPath' | 'meta' | 'query'>,
  ctx: { isAuthenticated: boolean; requireLogin: boolean },
): true | RouteLocationRaw {
  if (!ctx.requireLogin) return true
  const isPublic = to.meta?.public === true
  if (ctx.isAuthenticated) {
    if (to.name === 'login') {
      return sanitizeRedirect(to.query.redirect) ?? { path: '/' }
    }
    return true
  }
  if (isPublic) return true
  return { name: 'login', query: { redirect: to.fullPath } }
}

export interface RouteAccessContext {
  isAuthenticated: boolean
  requireLogin: boolean
  /** null=未探测 → 注册 fail-closed。 */
  registrationEnabled: boolean | null
}

/**
 * 组合守卫裁决（纯函数，便于单测）：先跑登录层（复用 resolveAuthNavigation，保留 redirect 清洗），
 * 再叠加 register 门禁。
 * - /register：已登录→原深链或首页；registrationEnabled!==true（关闭或未探测）→回 /login（fail-closed）。
 */
export function resolveRouteAccess(
  to: Pick<RouteLocationNormalized, 'name' | 'fullPath' | 'meta' | 'query'>,
  ctx: RouteAccessContext,
): true | RouteLocationRaw {
  const authDecision = resolveAuthNavigation(to, ctx)
  if (authDecision !== true) return authDecision

  if (to.name === 'register') {
    const redirect = sanitizeRedirect(to.query.redirect)
    if (ctx.isAuthenticated) return redirect ?? { path: '/' }
    if (ctx.registrationEnabled !== true) return authLink('login', redirect)
    return true
  }
  return true
}

/**
 * 同模块工作台内切能力（/m/rag → /m/rag/rag.upload.file）不要滚回顶部，
 * 交给页面内分区聚焦；跨模块 / 回总览仍归顶。
 */
export function resolveScrollBehavior(
  to: Pick<RouteLocationNormalized, 'name' | 'params'>,
  from: Pick<RouteLocationNormalized, 'name' | 'params'>,
): false | { top: number } {
  const sameWorkspace =
    (to.name === 'module' || to.name === 'capability') &&
    (from.name === 'module' || from.name === 'capability') &&
    String(to.params.moduleId ?? '') !== '' &&
    String(to.params.moduleId) === String(from.params.moduleId)
  if (sameWorkspace) return false
  return { top: 0 }
}

export const router = createRouter({
  // 与 vite base（VITE_BASE，默认 /）一致；静态站点 SPA 回退由 nginx try_files 处理。
  history: createWebHistory(import.meta.env.BASE_URL),
  routes,
  scrollBehavior(to, from) {
    return resolveScrollBehavior(to, from)
  },
})

router.beforeEach((to) => {
  const auth = useAuthStore()
  return resolveRouteAccess(to, {
    isAuthenticated: auth.isAuthenticated,
    requireLogin: REQUIRE_LOGIN,
    registrationEnabled: auth.publicConfig?.registrationEnabled ?? null,
  })
})
