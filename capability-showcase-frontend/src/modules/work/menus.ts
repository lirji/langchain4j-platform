import { isChatMode } from '../chat/modes'

// 不同对话模式共享业务标签。画像管理等独立能力仍使用自己的地址。
export function menuPath(path: string) {
  return path.startsWith('/m/chat/') && isChatMode(path.slice('/m/chat/'.length)) ? '/m/chat' : path
}

export const knowledgeItems = [
  ['知识库管理', '/work/libraries'],
  ['文档管理', '/m/rag/rag.documents.list'],
  ['上传文档', '/m/rag/rag.upload.file'],
  ['入库任务', '/m/rag/rag.ingestions.get'],
  ['数据源同步', '/work/sources'],
  ['知识审核与发布', '/work/review'],
  ['知识检索', '/m/rag/rag.query'],
  ['质量评测', '/work/quality'],
]

export const groups = [
  {
    name: '业务中心',
    icon: 'review',
    items: [
      ['通知中心', '/work/notifications'],
      ['流程记录', '/work/history'],
      ['我的任务', '/work/tasks'],
      ['审批待办', '/work/approvals'],
      ['发起退款', '/m/workflow/workflow.refund.start'],
      ['流程查询', '/m/workflow/workflow.instances.get'],
    ],
  },
  {
    name: 'AI 应用',
    icon: 'agent',
    items: [
      ['应用发布', '/work/applications'],
      ['Prompt 中心', '/work/prompts'],
      ['智能体配置', '/work/studio'],
      ['智能对话', '/m/chat'],
      ['我的智能体', '/work/agents'],
      ['智能体调试', '/m/agent'],
      ['数据问答', '/m/analytics'],
      ['多模态助手', '/m/multimodal'],
      ['记忆管理', '/memories'],
    ],
  },
  {
    name: '知识中心',
    icon: 'rag',
    items: knowledgeItems,
  },
  {
    name: '运营分析',
    icon: 'pulse',
    items: [
      ['运营与审计', '/work/operations'],
      ['用量与费用', '/work/usage'],
    ],
  },
  { name: '组织管理', icon: 'workflow', items: [['账号与权限', '/work/access']] },
  {
    name: '系统管理',
    icon: 'channel',
    items: [
      ['接入与运行检查', '/work/readiness'],
      ['模型路由', '/work/models'],
      ['插件市场', '/work/plugins'],
      ['渠道管理', '/m/channel'],
    ],
  },
]

export const menus = groups.flatMap((g) => g.items.map(([label, path]) => ({ label, path, icon: g.icon })))
