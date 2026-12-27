import { mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it } from 'vitest'
import { RouterLinkStub, setupCatalog } from '../test/interactionHarness'
import { loadCatalog } from '../test/fixtures'
import OverviewView from './OverviewView.vue'

describe('开发者中心模块筛选', () => {
  beforeEach(() => setupCatalog(''))

  it('接口路径和状态必须同时命中，清空后恢复完整目录', async () => {
    const view = mount(OverviewView, { global: { stubs: { RouterLink: RouterLinkStub } } })
    const input = view.get('input[type=search]')
    const modules = loadCatalog().modules
    const cap = modules.flatMap((m) => m.capabilities).find((c) => c.path.includes('/rag/'))!
    await input.setValue(cap.path.toUpperCase())
    await view.get('select').setValue(cap.state)
    expect(view.findAll('.ov__grid .mod').length).toBeGreaterThan(0)
    expect(view.findAll('.found-capabilities a').map((link) => link.attributes('data-to'))).toContain(
      `/m/${cap.module}/${cap.id}`,
    )
    await view.get('select').setValue(cap.state === 'ready' ? 'flag-off' : 'ready')
    expect(view.findAll('.ov__grid .mod')).toHaveLength(
      modules.filter((m) =>
        m.capabilities.some(
          (c) => c.path.includes(cap.path) && c.state === (cap.state === 'ready' ? 'flag-off' : 'ready'),
        ),
      ).length,
    )
    await input.setValue('no-module-with-this-name')
    expect(view.find('.module-empty').exists()).toBe(true)
    await view.get('.module-filter button').trigger('click')
    expect(view.findAll('.ov__grid .mod')).toHaveLength(modules.length)
    view.unmount()
  })
})
