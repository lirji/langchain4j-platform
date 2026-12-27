import { mount } from '@vue/test-utils'
import { defineComponent, ref } from 'vue'
import { expect, it, vi } from 'vitest'
import { vOptionList } from './optionList'

it('单选列表保留一个键盘入口，方向键跳过禁用项且不读取详情，换页后自动恢复入口', async () => {
  const load = vi.fn()
  const view = mount(defineComponent({
    directives: { optionList: vOptionList },
    setup() {
      const selected = ref('C')
      const rows = ref(['A', 'B', 'C', 'D'])
      return { rows, selected, load }
    },
    template: `
      <div>
        <ul role="listbox" v-option-list aria-label="测试清单">
          <li v-for="id in rows" :key="id" role="presentation">
            <button role="option" :disabled="id === 'B'" :aria-selected="selected === id"
              @click="selected = id; load(id)">{{id}}</button>
          </li>
        </ul>
        <button class="next" @click="rows = ['E', 'F']">下一页</button>
      </div>`,
  }), { attachTo: document.body })
  try {
    const entries = () => view.findAll<HTMLButtonElement>('[role=option]')
    const stops = () => entries().filter(item => !item.element.disabled && item.element.tabIndex === 0).map(el => el.text())
    expect(stops()).toEqual(['C'])
    entries()[2].element.focus()
    for (const init of [{ isComposing: true }, { keyCode: 229 }, { shiftKey: true }]) {
      await entries()[2].trigger('keydown', { key: 'End', ...init })
      expect(document.activeElement).toBe(entries()[2].element)
    }
    for (const [key, target] of [['ArrowUp','A'], ['ArrowDown','C'], ['End','D'], ['Home','A']]) {
      document.activeElement?.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, key }))
      expect(document.activeElement?.textContent).toBe(target)
      expect(stops()).toEqual([target])
      expect(view.get('[aria-selected=true]').text()).toBe('C')
    }
    expect(load).not.toHaveBeenCalled()
    await entries()[0].trigger('click')
    expect(load).toHaveBeenCalledOnce()
    expect(stops()).toEqual(['A'])
    await view.get('.next').trigger('click')
    expect(stops()).toEqual(['E'])
  } finally {
    view.unmount()
  }
})
