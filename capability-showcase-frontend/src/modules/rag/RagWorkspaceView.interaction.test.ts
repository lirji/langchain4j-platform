import { mount, flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useSessionStore } from '../../stores/session'
import RagWorkspaceView from './RagWorkspaceView.vue'
import CapabilityRunner from '../../components/capability/CapabilityRunner.vue'
import {
  buttonByText,
  cleanup,
  deferred,
  jsonResponse,
  RouterLinkStub,
  setupCatalog,
} from '../../test/interactionHarness'

/**
 * RAG 工作台交互测试：检索排序/高亮/visibility、文档分页/详情/删除/编码、乱序守卫、上传回流。
 * 疑似 bug（issue-08/12/13/15）以 skip+期望行为呈现。
 */

const doc = (id: string, name = id) => ({
  docId: id,
  tenantId: 'acme',
  displayName: name,
  contentType: 'text/plain',
  sizeBytes: 1536,
  segmentCount: 2,
  version: 1,
  uploadedAt: '2026-07-17T00:00:00Z',
  category: 'policy',
})
const config = (publicEnabled = false) => ({
  contractVersion: 2,
  publicEnabled,
  sharedImagesSupported: false,
  rag: {
    embeddingProvider: 'ollama',
    embeddingModel: 'nomic',
    semantic: true,
    vectorStoreProvider: 'qdrant',
    esHybridEnabled: true,
    fusionStrategy: 'rrf',
    graphEnabled: true,
    keywordHybridEnabled: true,
    multimodalEnabled: false,
  },
})
const opts = { global: { stubs: { RouterLink: RouterLinkStub } } }

async function settle(): Promise<void> {
  for (let i = 0; i < 4; i += 1) {
    await flushPromises()
    await new Promise((resolve) => setTimeout(resolve, 0))
  }
  await flushPromises()
}

describe('RagWorkspaceView interaction', () => {
  beforeEach(() => setupCatalog())
  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
    cleanup()
  })

  it('文档列表自动加载，搜索无匹配不会引导重复上传', async () => {
    const calls = vi.fn(async (url: string) => {
      if (url === '/rag/config') return jsonResponse(config())
      return jsonResponse({ items: [], page: 1, size: 10, total: 0, totalPages: 0 })
    })
    vi.stubGlobal('fetch', calls)
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag', capId: 'rag.documents.list' }, ...opts })
    await settle()
    expect(calls.mock.calls.filter(([url]) => url.startsWith('/rag/documents'))).toHaveLength(1)
    expect(wrapper.text()).toContain('上传第一份文档')
    await wrapper.get('input[type="search"]').setValue('不存在')
    await wrapper.get('.rag__lookup').trigger('submit')
    await settle()
    expect(wrapper.text()).toContain('未找到匹配文档')
    expect(wrapper.text()).not.toContain('上传第一份文档')
    wrapper.unmount()
  })

  it('检索 trim 参数、按 score 排序、展示服务端 visibility 与命中高亮', async () => {
    const fetchMock = vi.fn().mockImplementation((url: string) => {
      if (url === '/rag/config') return Promise.resolve(jsonResponse(config()))
      if (url === '/rag/query')
        return Promise.resolve(jsonResponse({
          hits: [
            { docId: 'low', score: 0.2, text: '退款 low', visibility: 'tenant' },
            { docId: 'high', score: 0.9, text: '退款 high', visibility: 'public' },
          ],
        }))
      throw new Error(`unexpected ${url}`)
    })
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    await wrapper.get('[aria-label="检索查询"]').setValue(' 退款 ')
    const nums = wrapper.findAll('.rag__params input[type="number"]')
    await nums[0].setValue('7')
    await nums[1].setValue('0.3')
    await wrapper.get('.rag__params input[type="text"]').setValue(' policy ')
    await buttonByText(wrapper, '检索').trigger('click')
    await settle()
    const call = fetchMock.mock.calls.find(([url]) => url === '/rag/query')! as [string, RequestInit]
    expect(JSON.parse(String(call[1].body))).toEqual({ query: '退款', topK: 7, minScore: 0.3, category: 'policy' })
    expect(wrapper.findAll('.rag__id').map((n) => n.text()).slice(-2)).toEqual(['high', 'low'])
    expect(wrapper.findAll('.rag__vis').some((n) => n.text() === '共享')).toBe(true)
    expect(wrapper.findAll('.rag__mark').map((n) => n.text())).toContain('退款')
    wrapper.unmount()
  })

  it('新检索不中断旧反馈，重试按原问题与编号发送，不重跑检索', async () => {
    const pending = deferred<Response>()
    const writes: { question: string; idempotencyKey: string }[] = []
    const searches: string[] = []
    let signal: AbortSignal | undefined
    vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
      if (url === '/rag/config') return jsonResponse(config())
      const input = JSON.parse(String(init.body))
      if (url === '/rag/query') {
        searches.push(input.query)
        return jsonResponse({ hits: input.query === '订单' ? [{ text: '订单明细' }] : [] })
      }
      writes.push(input)
      if (writes.length === 1) {
        signal = init.signal!
        return pending.promise
      }
      return jsonResponse({ id: 'receipt', input })
    })
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag', capId: 'rag.query' }, ...opts })
    await settle()
    const search = async (q: string) => {
      await wrapper.get('[aria-label="检索查询"]').setValue(q)
      await wrapper.get('.rag__search-actions button').trigger('click')
      await settle()
    }
    await wrapper.get('label:has(input[type="checkbox"]) input[type="checkbox"]').setValue(true)
    await search('退款')
    await search(' 退款 ')
    expect(writes).toHaveLength(1)
    await search('订单')
    expect(signal?.aborted).toBe(false)
    expect(wrapper.get('.rag__snapshot').text()).toContain('订单')
    pending.resolve(jsonResponse({}, 503))
    await settle()
    expect(wrapper.get('.rag__receipt').text()).toContain('此前问题反馈 · 退款')
    await buttonByText(wrapper, '仅重试反馈').trigger('click')
    await settle()
    expect(searches).toEqual(['退款', '退款', '订单'])
    expect(writes).toHaveLength(2)
    expect(writes[1]).toEqual(writes[0])
    expect(writes[1].question).toBe('退款')
    expect(wrapper.get('.rag__snapshot').text()).not.toContain('退款')
    await search(' 退款 ')
    expect(writes).toHaveLength(2)
    expect(wrapper.text()).toContain('已发送到知识运营收件箱')
    await search('换货')
    expect(writes[2].idempotencyKey).not.toBe(writes[0].idempotencyKey)
    wrapper.unmount()
  })

  it('切换凭据取消在途反馈，旧回执不会出现在新身份下', async () => {
    const pending = deferred<Response>()
    let signal: AbortSignal | undefined
    vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
      if (url === '/rag/config') return jsonResponse(config())
      if (url === '/rag/query') return jsonResponse({ hits: [] })
      signal = init.signal!
      return pending.promise
    })
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag', capId: 'rag.query' }, ...opts })
    await settle()
    const checkbox = wrapper.get('input[type="checkbox"]')
    await checkbox.setValue(true)
    await wrapper.get('[aria-label="检索查询"]').setValue('上一身份问题')
    await wrapper.get('.rag__search-actions button').trigger('click')
    await settle()
    expect(wrapper.get('.rag__receipt').text()).toContain('正在提交')
    useSessionStore().setApiKey('another-test-key')
    expect(signal?.aborted).toBe(true)
    pending.resolve(jsonResponse({}, 503))
    await settle()
    expect(wrapper.find('.rag__receipt').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('上一身份问题')
    expect((checkbox.element as HTMLInputElement).checked).toBe(false)
    wrapper.unmount()
  })

  it('检索空数组、不可解析响应、HTTP 错误走三个不同 UI 分支', async () => {
    const responses = [
      jsonResponse({ hits: [] }),
      jsonResponse({ answer: 'raw-only' }),
      jsonResponse({ message: 'bad query' }, 400),
    ]
    let index = 0
    vi.stubGlobal('fetch', vi.fn().mockImplementation((url: string) =>
      Promise.resolve(url === '/rag/config' ? jsonResponse(config()) : responses[index++]),
    ))
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    for (const expected of ['无命中', 'raw-only', 'bad query']) {
      await wrapper.get('[aria-label="检索查询"]').setValue(`q${index}`)
      await buttonByText(wrapper, '检索').trigger('click')
      await settle()
      expect(wrapper.text()).toContain(expected)
    }
    wrapper.unmount()
  })

  it('文档 list→分页→详情→删除：URL/状态串联正确', async () => {
    const fetchMock = vi.fn().mockImplementation((url: string, init?: RequestInit) => {
      if (url === '/rag/config') return Promise.resolve(jsonResponse(config()))
      if (url === '/rag/documents?page=1&size=10')
        return Promise.resolve(jsonResponse({ items: [doc('a/b ?中#', 'Policy')], page: 1, size: 10, total: 11, totalPages: 2 }))
      if (url === '/rag/documents?page=2&size=10')
        return Promise.resolve(jsonResponse({ items: [doc('p2')], page: 2, size: 10, total: 11, totalPages: 2 }))
      if (url.startsWith('/rag/documents/a%2Fb%20%3F%E4%B8%AD%23')) {
        return Promise.resolve(
          init?.method === 'DELETE' ? jsonResponse({ docId: 'a/b ?中#', deleted: true }) : jsonResponse(doc('a/b ?中#')),
        )
      }
      throw new Error(`unexpected ${url}`)
    })
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    await buttonByText(wrapper, '刷新文档').trigger('click')
    await settle()
    expect(wrapper.text()).toContain('Policy')
    expect(wrapper.text()).toContain('第 1 / 2 页')
    await buttonByText(wrapper, '详情').trigger('click')
    await settle()
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('a%2Fb%20%3F%E4%B8%AD%23'))).toBe(true)
    expect(wrapper.text()).toContain('文件类型')
    await buttonByText(wrapper, '删除').trigger('click')
    await buttonByText(wrapper, '确认删除').trigger('click')
    await settle()
    // 精确断言：DELETE 打到完整编码后的文档 URL（租户库无 visibility query）。
    expect(fetchMock.mock.calls.some(
      ([url, init]) =>
        url === '/rag/documents/a%2Fb%20%3F%E4%B8%AD%23?expectedVersion=1&expectedUploadedAt=2026-07-17T00%3A00%3A00Z' && (init as RequestInit)?.method === 'DELETE',
    )).toBe(true)
    expect(wrapper.find('.rag__detail').exists()).toBe(false)
    // 真实翻页：点击「下一页」→ 发 page=2 请求并渲染第二页内容。
    await buttonByText(wrapper, '下一页').trigger('click')
    await settle()
    expect(fetchMock.mock.calls.some(([url]) => url === '/rag/documents?page=2&size=10')).toBe(true)
    expect(wrapper.text()).toContain('第 2 / 2 页')
    expect(wrapper.text()).toContain('p2')
    wrapper.unmount()
  })

  it('共享 tab 双控后请求 visibility=public，tenant 慢响应不得覆盖 public 新结果', async () => {
    const tenant = deferred<Response>()
    const pub = deferred<Response>()
    const fetchMock = vi.fn().mockImplementation((url: string) => {
      if (url === '/rag/config') return Promise.resolve(jsonResponse(config(true)))
      if (url === '/rag/documents?page=1&size=10') return tenant.promise
      if (url === '/rag/documents?visibility=public&page=1&size=10') return pub.promise
      throw new Error(`unexpected ${url}`)
    })
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    await buttonByText(wrapper, '刷新文档').trigger('click')
    await buttonByText(wrapper, '共享知识库').trigger('click')
    pub.resolve(jsonResponse({ items: [doc('public-new')], page: 1, size: 10, total: 1, totalPages: 1 }))
    await settle()
    tenant.resolve(jsonResponse({ items: [doc('tenant-old')], page: 1, size: 10, total: 1, totalPages: 1 }))
    await settle()
    expect(wrapper.text()).toContain('public-new')
    expect(wrapper.text()).not.toContain('tenant-old')
    expect(wrapper.get('.rag__tab.active').text()).toContain('共享')
    wrapper.unmount()
  })

  it('共享命中详情拒绝错配响应，重试固定原文档和可见性', async () => {
    const requests: string[] = []
    vi.stubGlobal('fetch', async (url: string) => {
      if (url === '/rag/config') return jsonResponse(config(true))
      if (url === '/rag/query') return jsonResponse({ hits: [{ docId: 'a/b', visibility: 'public', text: '命中' }] })
      requests.push(url)
      if (requests.length === 1) return jsonResponse(doc('wrong', '错误文档'))
      if (requests.length === 2) return jsonResponse({}, 503)
      return jsonResponse(doc('a/b', '共享手册'))
    })
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag', capId: 'rag.query' }, ...opts })
    await settle()
    await wrapper.get('[aria-label="检索查询"]').setValue('政策')
    await wrapper.get('.rag__search-actions button').trigger('click')
    await settle()
    await buttonByText(wrapper, '查看文档').trigger('click')
    await settle()
    const panel = wrapper.get('.rag__detail')
    expect(panel.text()).not.toContain('错误文档')
    expect(panel.text()).toContain('文档 ID 不匹配')
    await buttonByText(wrapper, '重试详情').trigger('click')
    await settle()
    expect(panel.text()).toContain('503')
    await buttonByText(wrapper, '重试详情').trigger('click')
    await settle()
    expect(requests).toEqual(Array(3).fill('/rag/documents/a%2Fb?visibility=public'))
    expect(panel.text()).toContain('共享手册')
    expect(panel.text()).not.toContain('上传新版本')
    expect(wrapper.text()).not.toContain('尚未加载文档')
    await buttonByText(wrapper, '返回检索结果').trigger('click')
    await settle()
    expect(wrapper.find('.rag__detail').exists()).toBe(false)
    expect(wrapper.get('.rag__snapshot').text()).toContain('政策')
    wrapper.unmount()
  })

  it('删除未完成时读取其他详情，不解除删除锁，也不清除另一份文档详情', async () => {
    const deletion = deferred<Response>()
    let writes = 0
    vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
      if (url === '/rag/config') return jsonResponse(config())
      if (init.method === 'DELETE') {
        writes++
        return deletion.promise
      }
      if (url.includes('?page=')) return jsonResponse({
        items: writes ? [doc('b')] : [doc('a'), doc('b')], page: 1, size: 10, total: 2, totalPages: 1,
      })
      return jsonResponse(doc('b', '乙文档'))
    })
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag', capId: 'rag.documents.list' }, ...opts })
    await settle()
    await buttonByText(wrapper, '删除').trigger('click')
    await buttonByText(wrapper, '确认删除').trigger('click')
    await wrapper.findAll('button').filter(b => b.text() === '详情').at(-1)!.trigger('click')
    await settle()
    expect(buttonByText(wrapper, '删除中').attributes('disabled')).toBeDefined()
    expect(buttonByText(wrapper, '取消').attributes('disabled')).toBeDefined()
    expect(wrapper.get('.rag__del').attributes('disabled')).toBeDefined()
    deletion.resolve(jsonResponse({ docId: 'a', deleted: true }))
    await settle()
    expect(writes).toBe(1)
    expect(wrapper.get('.rag__detail').text()).toContain('乙文档')
    expect(wrapper.get('.rag__del').attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('刷新同一文档的新版本后撤销旧确认，删除成功与刷新失败分别显示，重试不重复删除', async () => {
    let version = 1
    let deletes = 0
    let failRefresh = true
    vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
      if (url === '/rag/config') return jsonResponse(config())
      if (init.method === 'DELETE') {
        deletes++
        return jsonResponse({ docId: 'a', deleted: true })
      }
      if (deletes && failRefresh) return jsonResponse({}, 503)
      const items = deletes ? [] : [{ ...doc('a', '合同'), version }]
      return jsonResponse({ items, page: 1, size: 10, total: items.length, totalPages: 1 })
    })
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag', capId: 'rag.documents.list' }, ...opts })
    await settle()
    const click = async (name: string) => {
      await buttonByText(wrapper, name).trigger('click')
      await settle()
    }
    await click('删除')
    version++
    await click('刷新文档')
    expect(wrapper.text()).not.toContain('确认删除')
    await click('删除')
    expect(wrapper.get('.rag__doc-actions').text()).toContain('合同 · v2')
    await click('确认删除')
    expect(wrapper.text()).toContain('已删除')
    expect(wrapper.text()).toContain('第 1 页加载失败')
    expect(wrapper.text()).not.toContain('上传第一份文档')
    failRefresh = false
    await click('重试本页')
    expect(deletes).toBe(1)
    expect(wrapper.text()).toContain('上传第一份文档')
    wrapper.unmount()
  })

  it('旧版本被服务端拒绝后必须刷新再确认，不自动删除新版', async () => {
    const writes: string[] = []
    vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
      if (url === '/rag/config') return jsonResponse(config())
      if (init.method === 'DELETE') {
        writes.push(url)
        return jsonResponse({}, 412)
      }
      return jsonResponse({ items: [{ ...doc('x'), version: writes.length + 1 }], page: 1, size: 10, total: 1, totalPages: 1 })
    })
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag', capId: 'rag.documents.list' }, ...opts })
    await settle()
    await wrapper.get('.rag__del').trigger('click')
    await buttonByText(wrapper, '确认删除').trigger('click')
    await settle()
    expect(wrapper.text()).toContain('已更新，本次未删除')
    expect(wrapper.get('.rag__del').attributes('disabled')).toBeDefined()
    await buttonByText(wrapper, '刷新文档').trigger('click')
    await settle()
    expect(wrapper.text()).not.toContain('确认删除')
    await wrapper.get('.rag__del').trigger('click')
    expect(wrapper.get('.rag__delete-target').text()).toContain('v2')
    expect(writes).toHaveLength(1)
    expect(writes[0]).toContain('expectedVersion=1')
    wrapper.unmount()
  })

  it('错配的删除回执不会清空列表，重新加载之前不能重复删除', async () => {
    let writes = 0
    vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
      if (url === '/rag/config') return jsonResponse(config())
      if (init.method === 'DELETE') {
        writes++
        return jsonResponse({ docId: 'another', deleted: true })
      }
      return jsonResponse({ items: [doc('x')], page: 1, size: 10, total: 1, totalPages: 1 })
    })
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag', capId: 'rag.documents.list' }, ...opts })
    await settle()
    await wrapper.get('.rag__del').trigger('click')
    await buttonByText(wrapper, '确认删除').trigger('click')
    await settle()
    expect(wrapper.text()).toContain('删除未确认')
    expect(wrapper.text()).not.toContain('已删除')
    expect(wrapper.get('.rag__del').attributes('disabled')).toBeDefined()
    await buttonByText(wrapper, '刷新文档').trigger('click')
    await settle()
    expect(wrapper.get('.rag__del').attributes('disabled')).toBeUndefined()
    expect(writes).toBe(1)
    wrapper.unmount()
  })

  it('翻页失败后保留草稿，重试沿用已提交的筛选条件和页码', async () => {
    const urls: string[] = []
    vi.stubGlobal('fetch', async (url: string) => {
      if (url === '/rag/config') return jsonResponse(config())
      urls.push(url)
      if (urls.length === 3) return jsonResponse({}, 503)
      const page = url.includes('page=2') ? 2 : 1
      return jsonResponse({ items: [doc('item' + page)], page, size: 10, total: 11, totalPages: 2 })
    })
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag', capId: 'rag.documents.list' }, ...opts })
    await settle()
    const input = wrapper.get('input[type="search"]')
    await input.setValue('合同')
    await wrapper.get('.rag__lookup').trigger('submit')
    await settle()
    await input.setValue('草稿')
    await buttonByText(wrapper, '下一页').trigger('click')
    await settle()
    expect(wrapper.text()).toContain('第 2 页加载失败')
    expect(wrapper.text()).toContain('按「合同」查询')
    expect(wrapper.find('.rag__doc').exists()).toBe(false)
    await buttonByText(wrapper, '重试本页').trigger('click')
    await settle()
    expect(urls[3]).toBe(urls[2])
    expect(wrapper.get('.rag__doc').text()).toContain('item2')
    expect((input.element as HTMLInputElement).value).toBe('草稿')
    wrapper.unmount()
  })

  it('两个详情请求乱序时保留最后点击的文档', async () => {
    const first = deferred<Response>()
    const second = deferred<Response>()
    const fetchMock = vi.fn().mockImplementation((url: string) => {
      if (url === '/rag/config') return Promise.resolve(jsonResponse(config()))
      if (url.includes('?page='))
        return Promise.resolve(jsonResponse({ items: [doc('a'), doc('b')], page: 1, size: 10, total: 2, totalPages: 1 }))
      if (url === '/rag/documents/a') return first.promise
      if (url === '/rag/documents/b') return second.promise
      throw new Error(`unexpected ${url}`)
    })
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    await buttonByText(wrapper, '刷新文档').trigger('click')
    await settle()
    const details = wrapper.findAll('button').filter((b) => b.text() === '详情')
    await details[0].trigger('click')
    await details[1].trigger('click')
    second.resolve(jsonResponse(doc('b', 'NEW')))
    await settle()
    first.resolve(jsonResponse(doc('a', 'OLD')))
    await settle()
    expect(wrapper.get('.rag__detail').text()).toContain('NEW')
    expect(wrapper.get('.rag__detail').text()).not.toContain('OLD')
    wrapper.unmount()
  })

  it('上传 Runner success 回调将文档页归 1 并刷新', async () => {
    const fetchMock = vi.fn().mockImplementation((url: string) =>
      Promise.resolve(
        url === '/rag/config'
          ? jsonResponse(config())
          : jsonResponse({ items: [], page: 1, size: 10, total: 0, totalPages: 1 }),
      ),
    )
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    const upload = wrapper
      .findAllComponents(CapabilityRunner)
      .find((r) => (r.props('cap') as { id: string }).id === 'rag.upload.json')!
    upload.vm.$emit('result', { cap: upload.props('cap'), data: { docId: 'new' }, status: 200 })
    await settle()
    expect(fetchMock.mock.calls.some(([url]) => url === '/rag/documents?page=1&size=10')).toBe(true)
    wrapper.unmount()
  })

  it('issue-08 回归：topK/minScore 越界时不发请求并显示字段错误', async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse(config()))
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    await wrapper.get('[aria-label="检索查询"]').setValue('q')
    const nums = wrapper.findAll('.rag__params input[type="number"]')
    await nums[0].setValue('0')
    await nums[1].setValue('2')
    await buttonByText(wrapper, '检索').trigger('click')
    expect(fetchMock.mock.calls.filter(([url]) => url === '/rag/query')).toHaveLength(0)
    expect(wrapper.text()).toContain('TopK 不能小于 1')
    expect(wrapper.text()).toContain('最低分 不能大于 1')
    // 上界与负值同样禁发
    await nums[0].setValue('51')
    await nums[1].setValue('-0.1')
    await buttonByText(wrapper, '检索').trigger('click')
    expect(fetchMock.mock.calls.filter(([url]) => url === '/rag/query')).toHaveLength(0)
    // 合法值恢复可检索
    await nums[0].setValue('5')
    await nums[1].setValue('0.5')
    fetchMock.mockResolvedValueOnce(jsonResponse({ hits: [] }))
    await buttonByText(wrapper, '检索').trigger('click')
    await settle()
    expect(fetchMock.mock.calls.filter(([url]) => url === '/rag/query')).toHaveLength(1)
    wrapper.unmount()
  })

  it('issue-12 回归：结果高亮绑定 submittedQuery，而非请求期间编辑后的 query', async () => {
    const result = deferred<Response>()
    vi.stubGlobal('fetch', vi.fn().mockImplementation((url: string) =>
      url === '/rag/config' ? Promise.resolve(jsonResponse(config())) : result.promise,
    ))
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    await wrapper.get('[aria-label="检索查询"]').setValue('退款')
    await buttonByText(wrapper, '检索').trigger('click')
    await wrapper.get('[aria-label="检索查询"]').setValue('订单')
    result.resolve(jsonResponse({ hits: [{ text: '退款政策', score: 1 }] }))
    await settle()
    expect(wrapper.get('.rag__mark').text()).toBe('退款')
    expect(wrapper.get('.rag__snapshot').text()).toContain('检索结果 · 退款')
    expect(wrapper.get('.rag__snapshot').text()).toContain('输入已更改')
    wrapper.unmount()
  })

  it('issue-13 回归：当前 graph ready 时不得硬编码显示「未启用」', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(jsonResponse(config())))
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    const graphSection = wrapper.findAll('section').find((s) => s.text().includes('GraphRAG'))!
    expect(graphSection.text()).not.toContain('未启用')
    wrapper.unmount()
  })

  it('命中「查看文档」按 hit.visibility 拉详情', async () => {
    const fetchMock = vi.fn().mockImplementation((url: string) => {
      if (url === '/rag/config') return Promise.resolve(jsonResponse(config()))
      if (url === '/rag/query')
        return Promise.resolve(jsonResponse({
          hits: [{ docId: 'hit-1', score: 0.9, text: '退款政策', visibility: 'tenant' }],
        }))
      if (url === '/rag/documents/hit-1') return Promise.resolve(jsonResponse(doc('hit-1', 'Hit Doc')))
      throw new Error(`unexpected ${url}`)
    })
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    await wrapper.get('[aria-label="检索查询"]').setValue('退款')
    await buttonByText(wrapper, '检索').trigger('click')
    await settle()
    await buttonByText(wrapper, '查看文档').trigger('click')
    await settle()
    expect(fetchMock.mock.calls.some(([url]) => url === '/rag/documents/hit-1')).toBe(true)
    expect(wrapper.get('.rag__detail').text()).toContain('hit-1')
    wrapper.unmount()
  })

  it('跟踪入库任务：粘贴 jobId 后请求 GET /rag/ingestions/{id}', async () => {
    const fetchMock = vi.fn().mockImplementation((url: string) => {
      if (url === '/rag/config') return Promise.resolve(jsonResponse(config()))
      if (url === '/rag/ingestions/job-9')
        return Promise.resolve(jsonResponse({
          jobId: 'job-9',
          documentId: 'doc-9',
          documentVersion: 1,
          status: 'READY',
          sinks: { VECTOR: 'SUCCEEDED' },
        }))
      if (url === '/rag/documents?page=1&size=10') return Promise.resolve(jsonResponse({ items: [], page: 1, size: 10, total: 0, totalPages: 1 }))
      throw new Error(`unexpected ${url}`)
    })
    vi.stubGlobal('fetch', fetchMock)
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    await wrapper.get('[aria-label="入库任务 ID"]').setValue('job-9')
    await wrapper.get('.ki-track').trigger('submit')
    await settle()
    expect(fetchMock.mock.calls.some(([url]) => url === '/rag/ingestions/job-9')).toBe(true)
    expect(wrapper.text()).toContain('已可检索')
    expect(wrapper.text()).toContain('doc-9')
    expect(wrapper.text()).toContain('去知识检索验证')
    wrapper.unmount()
  })

  it('issue-15 回归：卸载时中止专用检索 fetch，旧响应不得继续占连接', async () => {
    let searchSignal: AbortSignal | undefined
    const never = new Promise<Response>(() => {})
    vi.stubGlobal('fetch', vi.fn().mockImplementation((url: string, init?: RequestInit) => {
      if (url === '/rag/config') return Promise.resolve(jsonResponse(config()))
      searchSignal = init?.signal ?? undefined
      return never
    }))
    const wrapper = mount(RagWorkspaceView, { props: { moduleId: 'rag' }, ...opts })
    await settle()
    await wrapper.get('[aria-label="检索查询"]').setValue('q')
    await buttonByText(wrapper, '检索').trigger('click')
    wrapper.unmount()
    expect(searchSignal?.aborted).toBe(true)
  })
})
