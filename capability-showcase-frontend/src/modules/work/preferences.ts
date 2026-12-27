import { inject, provide, reactive, ref, watch, type InjectionKey } from 'vue'
import { useAuthStore } from '../../stores/auth'
import { useSessionStore } from '../../stores/session'
import { useKnowledgeScope } from '../rag/useKnowledgeScope'
import { useWorkspacePermissions } from './permissions'
import { useRoute, useRouter } from 'vue-router'

export const sizes = [10, 20, 50, 100]
const defaults = () => ({
  size: 10,
  fixed: [] as string[],
  density: 'standard',
  start: '/',
  guide: true,
  layout: 'cards',
  pins: [
    '/m/chat',
    '/m/rag/rag.query',
    '/work/agents',
    '/m/analytics',
    '/m/workflow/workflow.refund.start',
    '/work/readiness',
    '/work/notifications',
  ],
  recent: [] as string[],
  stars: [] as string[],
  steps: [] as string[],
})
type Preferences = ReturnType<typeof defaults>
const key: InjectionKey<Preferences> = Symbol('workspace')
export function usePreferences() {
  return inject(key, reactive(defaults()))
}
export function usePageSize() {
  return ref(usePreferences().size)
}
export function toggle(items: string[], key: string) {
  const i = items.indexOf(key)
  if (i < 0) items.push(key)
  else items.splice(i, 1)
}
// 仅保存菜单路径、显示偏好、收藏 ID 和引导进度。密钥会话全部留在内存。
export function providePreferences() {
  const session = useSessionStore(),
    auth = useAuthStore(),
    route = useRoute(),
    router = useRouter()
  const prefs = reactive(defaults())
  provide(key, prefs)
  let storage = '',
    first = true
  const { available } = useWorkspacePermissions()
  const valid = (p: string) => available.value.some((m) => m.path === p)
  watch(
    useKnowledgeScope(),
    () => {
      storage = ''
      const fresh = defaults()
      if (session.credentialMode === 'bearer' && auth.user?.username && auth.user.tenant) {
        storage = 'workspace.v1.' + JSON.stringify([auth.user.tenant, auth.user.username])
        try {
          const v = JSON.parse(localStorage.getItem(storage) || '{}')
          for (const name of ['fixed', 'recent', 'pins', 'steps', 'stars'] as const) {
            if (Array.isArray(v[name]))
              fresh[name] = v[name]
                .filter(
                  (p: unknown) => typeof p === 'string' && (name === 'steps' || name === 'stars' || valid(p)),
                )
                .slice(0, 200)
          }
          if (['standard', 'compact', 'roomy'].includes(v.density)) fresh.density = v.density
          if (sizes.includes(v.size)) fresh.size = v.size
          if (valid(v.start)) fresh.start = v.start
          fresh.guide = v.guide !== false
          if (v.layout === 'list') fresh.layout = 'list'
        } catch {
          /* 存储不可用时保持默认 */
        }
      }
      fresh.pins = fresh.pins.filter(valid)
      Object.assign(prefs, fresh)
      first = true
    },
    { immediate: true, flush: 'sync' },
  )
  watch(prefs, () => {
    if (storage)
      try {
        localStorage.setItem(storage, JSON.stringify(prefs))
      } catch {
        /* 仅当前会话有效 */
      }
  })
  watch(
    [() => route.path, useKnowledgeScope()],
    ([path]) => {
      if (!session.hasCredential || !route.matched.length || route.meta.public) return
      if (first && path === '/' && prefs.start !== '/' && !route.hash && !Object.keys(route.query).length)
        void router.replace(prefs.start)
      first = false
      if (valid(path)) prefs.recent = [path, ...prefs.recent.filter((p) => p !== path)].slice(0, 6)
    },
    { immediate: true, flush: 'post' },
  )
  return prefs
}
