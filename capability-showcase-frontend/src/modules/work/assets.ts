import { governanceJson } from '../../api/governanceTransport'
import { rows } from './read'
import type { RunContext } from '../../types/api'
export const root = '/chat/workspace'
export interface Config {
  documents?: string[]
  locations?: Record<string,{folder:string;tags:string}>
  pins?: Record<string, number>
  prompt?: string
  model?: string
  library?: string
  tool?: string
  fallback?: string
  rpm?: number
  provider?: string
}
export interface Asset {
  id: string
  title: string
  kind: string
  state: string
  revision: number
  mine: boolean
  createdAt: number
  config: Config
}
export const states: Record<string, string> = {
  DRAFT: '草稿',
  PERSONAL: '个人发布',
  TEAM: '租户共享',
  OFF: '已停用',
}
export const list = (
  kind: string,
  ctx: RunContext,
  offset = 0,
  term = '',
  live = false,
  limit = 50,
  state = '',
  sort = 'updated',
) =>
  rows<Asset>(
    root +
      '/assets?kind=' +
      kind +
      '&offset=' +
      offset +
      '&live=' +
      live +
      '&term=' +
      encodeURIComponent(term) +
      '&limit=' +
      limit +
      '&sort=' +
      encodeURIComponent(sort) +
      '&state=' +
      encodeURIComponent(state),
    ctx,
  )
export const history = (id: string, ctx: RunContext, before?: number) =>
  rows<Asset>(root + '/assets/' + id + '/history' + (before ? '?before=' + before : ''), ctx)
export const save = (a: Asset, state: string, ctx: RunContext) =>
  governanceJson<Asset>(root + '/assets/' + a.id, ctx, 'PUT', {
    kind: a.kind,
    title: a.title,
    config: a.config,
    state,
    expected: a.revision,
  })
