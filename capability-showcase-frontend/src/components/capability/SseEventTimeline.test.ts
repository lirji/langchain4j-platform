import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import SseEventTimeline from './SseEventTimeline.vue'
import type { SseEvent } from '../../api/sse'

function ev(event: string, data: unknown): SseEvent {
  return { event, data: typeof data === 'string' ? data : JSON.stringify(data) }
}

describe('SseEventTimeline', () => {
  it('流式中无事件 → 等待任务事件占位，绝不出现「等待首个 token」（回归断言）', () => {
    const w = mount(SseEventTimeline, { props: { events: [], status: 'streaming' } })
    expect(w.text()).toContain('等待任务事件')
    expect(w.text()).not.toContain('等待首个 token')
  })

  it('待机无事件 → 空态提示', () => {
    const w = mount(SseEventTimeline, { props: { events: [], status: 'idle' } })
    expect(w.text()).toContain('尚无事件')
    expect(w.text()).not.toContain('等待首个 token')
  })

  it('按到达顺序渲染命名事件与格式化 data', () => {
    const events: SseEvent[] = [
      ev('PENDING', { taskId: 't1', status: 'PENDING' }),
      ev('RUNNING', { taskId: 't1', status: 'RUNNING' }),
      ev('SUCCEEDED', { taskId: 't1', status: 'SUCCEEDED', result: 42 }),
    ]
    const w = mount(SseEventTimeline, { props: { events, status: 'done' } })
    const text = w.text()
    expect(text).toContain('PENDING')
    expect(text).toContain('RUNNING')
    expect(text).toContain('SUCCEEDED')
    expect(text).toContain('t1')
  })

  it('非 JSON data 原样显示，不崩溃', () => {
    const w = mount(SseEventTimeline, {
      props: { events: [ev('RUNNING', 'not-json-payload')], status: 'streaming' },
    })
    expect(w.exists()).toBe(true)
    expect(w.text()).toContain('not-json-payload')
  })
})

describe('DAG 诊断', () => {
  it('展示恢复片段、未知成本及观测缺口，展开后可核对任务与 Trace', async () => {
    const event = ev('dag-diagnostic-summary', { taskId: 't1', data: {
      kind: 'summary', schemaVersion: 1, status: 'DONE', executionId: 'run1', traceId: 'trace1',
      resumed: true, historyComplete: false, observedModelCalls: 2, knownInputTokens: 0,
      knownOutputTokens: 18, unknownUsageCalls: 1, estimatedCostUsd: null, tenantId: 'private',
    } })
    const w = mount(SseEventTimeline, { props: { events: [event, event], status: 'done' } })
    expect(w.text()).toContain('恢复后的执行片段')
    expect(w.text()).toContain('历史不完整')
    expect(w.text()).toContain('预估费用未知')
    expect(w.text()).toContain('用量未知 1 次')
    expect(w.text()).not.toContain('private')
    expect(w.text()).not.toContain('模型调用4')
    await w.find('summary').trigger('click')
    expect(w.find('details').text()).toContain('trace1')
    expect(w.find('details').text()).toContain('t1')
  })

  it('展示工具重跑原因、调用费用，拒绝回显协议不匹配的数据', () => {
    const fields = { schemaVersion: 1, role: 'worker', attempt: 2, durationMs: 50, status: 'DONE' }
    const events = [
      ev('dag-diagnostic-operation', { ...fields, kind: 'operation', reason: 'non_reusable_tools', queueMs: 5 }),
      ev('dag-diagnostic-model', { ...fields, kind: 'model', model: 'chat-default', estimatedCostUsd: '0.000015' }),
      ev('dag-diagnostic-summary', { schemaVersion: 2, prompt: 'hidden-value' }),
    ]
    const w = mount(SseEventTimeline, { props: { events, status: 'done' } })
    expect(w.text()).toContain('工具需重新执行')
    expect(w.text()).toContain('排队5 ms')
    expect(w.text()).toContain('0.000015 USD')
    expect(w.text()).toContain('无法识别')
    expect(w.text()).not.toContain('hidden-value')
  })
})
