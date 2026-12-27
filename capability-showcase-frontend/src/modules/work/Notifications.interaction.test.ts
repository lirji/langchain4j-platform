import { defineComponent, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { buttonByText, cleanup, jsonResponse, setupCatalog } from '../../test/interactionHarness'
import { provideDesk } from './desk'
import Notifications from './Notifications.vue'

// 真实 RouterLink 的 href 使链接可聚焦，测试也需要保留这个行为。
const RouterLinkStub = { props: ['to'], template: '<a :href="to" @click.prevent><slot /></a>' }
const host = defineComponent({
  components: { Notifications },
  setup() {
    provideDesk()
    return { open: ref(true) }
  },
  template: '<Notifications v-if="open" />',
})

let state: 'ready' | 'failed' | 'partial' | 'short' | 'moved' | 'unknown'
beforeEach(() => {
  setupCatalog()
  state = 'ready'
  vi.stubGlobal('fetch', async (url: string) => {
    if (state === 'unknown' && url.endsWith('/read')) return jsonResponse({}, 503)
    if (state === 'failed' || (state === 'partial' && url === '/async/tasks')) return jsonResponse({}, 503)
    if (url.endsWith('/quota'))
      return jsonResponse({ user: 'alice', userUsed: 0, userLimit: 0, tenantUsed: 0, tenantLimit: 0, admin: false })
    if (url.endsWith('/departments'))
      return jsonResponse({ department: '', used: 0, limit: 0, admin: false })
    if (url !== '/async/tasks') return jsonResponse([])
    const tasks = Array.from({ length: state === 'short' ? 12 : 24 }, (_, i) => ({
      status: 'FAILED', taskId: 'run-' + (i + 1), kind: 'analysis',
    }))
    if (state === 'moved') tasks.unshift(...tasks.splice(21, 1))
    return jsonResponse(tasks)
  })
})
afterEach(() => {
  vi.unstubAllGlobals()
  cleanup()
})

async function thirdPage() {
  const view = mount(host, { attachTo: document.body, global: { stubs: { RouterLink: RouterLinkStub } } })
  const click = async (label: string) => {
    await buttonByText(view, label).trigger('click')
    await flushPromises()
  }
  await flushPromises()
  await view.get('input[type=search]').setValue('run-')
  await click('任务')
  await click('下一页')
  await click('下一页')
  expect(view.get('article').text()).toContain('run-21')
  return { view, click }
}

it('连续失败与部分来源恢复不覆盖原页，完整结果变短时回退到有效末页', async () => {
  const { view, click } = await thirdPage()
  for (state of ['failed', 'failed', 'partial'] as const) {
    await click('刷新')
    expect(view.find('article').exists()).toBe(false)
    if (state === 'failed') expect(view.text()).toContain('第 3 页的位置')
  }
  state = 'ready'
  await click('刷新')
  expect(view.get('article').text()).toContain('run-21')
  state = 'short'
  await click('刷新')
  expect(view.get('article').text()).toContain('run-11')
  state = 'ready'
  await click('刷新')
  expect(view.get('article').text()).toContain('run-11')
  view.unmount()
})

it.each(['原始位置', '移动记录', '修改搜索', '移动焦点'])('返回通知时来源不可用，恢复后处理%s', async scenario => {
  const { view, click } = await thirdPage()
  await view.get('[data-notice="task:run-22:FAILED"]').trigger('click')
  view.vm.open = false
  await flushPromises()
  state = 'failed'
  view.vm.open = true
  await flushPromises()
  expect(view.text()).toContain('第 3 页的位置')
  const input = view.get<HTMLInputElement>('input[type=search]')
  if (scenario === '修改搜索') await input.setValue('run-1')
  if (scenario === '移动焦点') input.element.focus()
  state = scenario === '移动记录' ? 'moved' : 'ready'
  await click('刷新')
  if (scenario === '修改搜索') {
    expect(view.get('article').text()).toContain('run-1')
    expect(view.find('[data-notice="task:run-22:FAILED"]').exists()).toBe(false)
  } else if (scenario === '移动焦点') {
    expect(document.activeElement).toBe(input.element)
  } else {
    expect(document.activeElement?.getAttribute('data-notice')).toBe('task:run-22:FAILED')
    expect(view.get('article').text()).toContain(scenario === '移动记录' ? 'run-22' : 'run-21')
  }
  view.unmount()
})

it('只看未读暂时不可用时仍可浏览，恢复后再定位原通知', async () => {
  const { view, click } = await thirdPage()
  await view.get('input[type=checkbox]').setValue(true)
  await click('下一页')
  await click('下一页')
  await view.get('[data-notice="task:run-22:FAILED"]').trigger('click')
  view.vm.open = false
  await flushPromises()
  state = 'unknown'
  view.vm.open = true
  await flushPromises()
  expect(view.get('article').text()).toContain('已读状态未知')
  expect(view.get<HTMLInputElement>('input[type=checkbox]').element.disabled).toBe(true)
  state = 'moved'
  await click('刷新')
  expect(view.get<HTMLInputElement>('input[type=checkbox]').element.checked).toBe(true)
  expect(document.activeElement?.getAttribute('data-notice')).toBe('task:run-22:FAILED')
  view.unmount()
})
