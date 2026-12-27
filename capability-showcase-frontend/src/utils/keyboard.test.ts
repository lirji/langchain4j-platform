import { mount } from '@vue/test-utils'
import { expect, it, vi } from 'vitest'
import PageNav from '../modules/_shared/PageNav.vue'
import FileField from '../components/form/fields/FileField.vue'

it.each([{ isComposing: true }, { keyCode: 229 }, { repeat: true }, { shiftKey: true }, { metaKey: true }])(
  '页码确认、选择文件不处理组合输入 %o',
  async init => {
    const page = mount(PageNav, { props: { page: 1, label: '记录', count: 500 } })
    const field = mount(FileField, { props: { fieldId: 'test-file' } })
    const open = vi.spyOn(field.get('input').element, 'click').mockImplementation(() => {})
    const destination = page.get('input')
    await destination.setValue('3')
    const picker = field.get('.dropzone')
    for (const control of [picker, destination]) {
      await control.trigger('keydown', { key: 'Enter', ...init })
      const used = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })
      used.preventDefault()
      control.element.dispatchEvent(used)
    }
    expect(page.emitted('change')).toBeUndefined()
    expect(open).not.toHaveBeenCalled()
    await destination.trigger('keydown', { key: 'Enter' })
    await picker.trigger('keydown', { key: ' ' })
    expect(page.emitted('change')).toEqual([[3]])
    expect(open).toHaveBeenCalledTimes(1)
    open.mockRestore()
    page.unmount()
    field.unmount()
  },
)
