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
})
