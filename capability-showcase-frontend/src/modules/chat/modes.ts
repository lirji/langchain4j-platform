export const chatModes = [
  { id: 'chat.sync', label: '同步' },
  { id: 'chat.stream', label: '流式' },
  { id: 'chat.auto', label: '意图路由' },
  { id: 'chat.cascade', label: '级联降级' },
  { id: 'chat.mcp', label: 'MCP 工具' },
  { id: 'chat.memory', label: '长期记忆' },
]

export const isChatMode = (id: string) => chatModes.some(mode => mode.id === id)
