import { createPinia, setActivePinia } from 'pinia'
import { mount, flushPromises } from '@vue/test-utils'
import { createRouter, createMemoryHistory } from 'vue-router'
import { expect, it, vi } from 'vitest'
import { useAuthStore } from '../../stores/auth'
import RegisterView from './RegisterView.vue'

it('未开放时无表单，注册等待时忽略重复提交，失败后保留字段并可重试', async () => {
  setActivePinia(createPinia())
  const auth = useAuthStore()
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/login', name: 'login', component: { template: '<div/>' } },
  ] })
  await router.push('/login')
  const view = mount(RegisterView, { global: { plugins: [router] } })
  expect(view.find('form').exists()).toBe(false)
  auth.publicConfig = { registrationEnabled: true, passwordMinLength: 8, passwordMaxLength: 64 }
  await flushPromises()
  let reject!: (error: Error) => void
  const register = vi.spyOn(auth, 'register').mockImplementation(() => new Promise((_, fail) => { reject = fail }))
  await view.get('#reg-username').setValue('sample')
  for (const id of ['reg-password', 'reg-confirm']) await view.get('#' + id).setValue('offline-example')
  await view.get('form').trigger('submit')
  await view.get('form').trigger('submit')
  expect(register).toHaveBeenCalledOnce()
  reject(new Error('注册暂不可用'))
  await flushPromises()
  expect(view.get('[role=alert]').text()).toBeTruthy()
  expect(view.get<HTMLInputElement>('#reg-username').element.value).toBe('sample')
  expect(view.get('button[type=submit]').attributes('disabled')).toBeUndefined()
  view.unmount()
})
