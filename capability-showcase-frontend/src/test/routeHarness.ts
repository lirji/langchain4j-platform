import type { Component } from 'vue'
import { mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter, RouterView } from 'vue-router'

/** 把页面放入活动路由，让离开和参数更新守卫通过 Vue Router 的真实导航注册、触发和释放。 */
export async function mountRoutePage(component: Component, options: {
  props?: Record<string, unknown>
  attachTo?: HTMLElement
  path?: string
} = {}) {
  const path = options.path ?? '/subject'
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/m/:moduleId', component, props: true },
      {
        path: '/work/approvals',
        component,
        props: route => ({ initialId: typeof route.query.id === 'string' ? route.query.id : '' }),
      },
      { path: '/subject', component },
      { path: '/:pathMatch(.*)*', component: { template: '<main>目标页</main>' } },
    ],
  })
  await router.push(path)
  return mount(RouterView, {
    attachTo: options.attachTo,
    attrs: options.props,
    global: { plugins: [router] },
  })
}
