import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import ResultTable from './ResultTable.vue'

function table() {
  return mount(ResultTable, {
    props: { rows: [{ name: 'C' }, { name: 'A' }, { name: 'B' }] },
  })
}

describe('结果表格', () => {
  it('排序按升序、降序、原始顺序循环，保留原数据顺序', async () => {
    const wrapper = table()
    const order = wrapper.get('.rt__order')
    for (const first of ['A', 'C', 'C']) {
      await order.trigger('click')
      expect(wrapper.get('tbody tr').text()).toContain(first)
    }
    expect(wrapper.get('[aria-sort]').attributes('aria-sort')).toBe('none')
    expect(wrapper.findAll('tbody tr')[1].text()).toContain('A')
  })

  it('部分选择有提示，清空或修改筛选后不保留旧选择', async () => {
    const wrapper = table()
    const all = wrapper.get<HTMLInputElement>('thead input')
    await wrapper.get('tbody input').setValue(true)
    expect(all.element.indeterminate).toBe(true)
    await wrapper
      .findAll('button')
      .find((button) => button.text() === '清空选择')!
      .trigger('click')
    expect(all.element.indeterminate).toBe(false)
    await all.setValue(true)
    expect(wrapper.text()).toContain('导出已选 3 条')
    await wrapper.get('input[type=search]').setValue('not-found')
    expect(wrapper.text()).not.toContain('导出已选')
    expect(all.element.disabled).toBe(true)
  })

  it('按排序后的序号连续查看，跨页定位并关闭后保留位置', async () => {
    const rows = Array.from({ length: 12 }, (_, i) => ({ name: 12 - i }))
    const view = mount(ResultTable, { props: { rows } })
    await view.get('.rt__order').trigger('click')
    await view.findAll('tbody .rt__action button')[9].trigger('click')
    expect(view.get('.rt__pager').text()).toContain('10 / 12')
    await view.findAll('.rt__pager button')[1].trigger('click')
    expect(view.get('.rt__detail p').text()).toBe('11')
    expect(view.findAll('tbody tr')).toHaveLength(2)
    await view.findAll('.rt__pager button')[1].trigger('click')
    expect(view.findAll('.rt__pager button')[1].attributes('disabled')).toBeDefined()
    await view.findAll('.rt__pager button')[0].trigger('click')
    await view.get('dialog header button').trigger('click')
    expect(view.find('dialog').exists()).toBe(false)
    expect(view.get('tbody .rt__td').text()).toBe('11')
    view.unmount()
  })
  it('服务端分页只浏览当前已加载数据，替换数据后关闭旧详情', async () => {
    const view = mount(ResultTable, { props: { rows: [{ name: 'A' }, { name: 'B' }], serverPage: true } })
    await view.get('tbody .rt__action button').trigger('click')
    expect(view.get('.rt__pager').text()).toContain('本页 1 / 2')
    await view.setProps({ rows: [{ name: 'C' }] })
    expect(view.find('dialog').exists()).toBe(false)
    view.unmount()
  })

  it('移动摘要仅收起空值，保留零、布尔值、权限标记和排序列', async () => {
    const rows = [{ id: 1, missing: null, empty: '', elapsed: 0, active: false, scope: '—', state: '未上报' }]
    const view = mount(ResultTable, { props: { rows } })
    expect(view.findAll('td.rt__blank').map((cell) => cell.attributes('data-label'))).toEqual([
      'missing',
      'empty',
    ])
    await view.get('[aria-label="排序字段"]').setValue('missing')
    expect(view.findAll('td.rt__blank')).toHaveLength(1)
    await view.get('.rt__mobile-sort button').trigger('click')
    expect(view.findAll('td.rt__blank')).toHaveLength(0)
    view.unmount()
  })
})

it('输入法选词和按住回车不保存半成品，单次回车保存最终视图名', async () => {
  const view = table()
  const input = view.get<HTMLInputElement>('[aria-label="视图名称"]')
  await input.setValue('复核')
  for (const init of [{ isComposing: true }, { keyCode: 229 }, { repeat: true }, { ctrlKey: true }]) {
    await input.trigger('keydown', { key: 'Enter', ...init })
    expect(view.find('.rt__saved').exists()).toBe(false)
    expect(input.element.value).toBe('复核')
  }
  await input.trigger('keydown', { key: 'Enter' })
  expect(view.get('.rt__saved').text()).toContain('复核')
  view.unmount()
})
