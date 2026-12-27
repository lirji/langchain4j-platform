import { clearedCount } from './memoryReceipt'
import type { RunContext } from '../types/api'
import { governanceJson } from './governanceTransport'
export interface MemoryEntry {
  confidence?: number | null
  visibility?: string; audience?: string; importance?: number; useCount?: number
  recordId: number; id: string; text: string; type: string | null; createdAtEpochMs: number
  sourceChatId: string | null; state: 'PENDING' | 'ACTIVE'; version: number; pinned: boolean; expiresAtEpochMs: number | null
}
export interface MemorySnapshot { autoExtract?: boolean; enabled: boolean; generation: number; items: MemoryEntry[] }
export interface MemoryAudit { auditId: number; recordId: number; action: string; version: number; occurredAtEpochMs: number }
export interface MemoryDecision {
  expectedVersion: number; action: 'APPROVE' | 'REJECT' | 'FORGET' | 'UPDATE' | 'PIN' | 'UNPIN' | 'REPLACE' | 'MERGE'
  targetId?: number; targetVersion?: number
  text?: string; type?: string | null; expiresAtEpochMs?: number | null
}
export const fetchMemory = (ctx: RunContext) => governanceJson<MemorySnapshot>('/memory/governance', ctx)
export const decideMemory = (id: number, body: MemoryDecision, ctx: RunContext) =>
  governanceJson<void>(`/memory/governance/${id}/decision`, ctx, 'POST', body)
export const setMemoryEnabled = (enabled: boolean, expectedGeneration: number, ctx: RunContext) =>
  governanceJson<void>('/memory/governance/settings', ctx, 'PUT', { enabled, expectedGeneration })
export const fetchMemoryAudit = (ctx: RunContext) => governanceJson<MemoryAudit[]>('/memory/governance/audit?limit=50', ctx)
export interface MemoryVersion { version: number; text: string; type: string | null; occurredAtEpochMs: number }
export interface MemoryHit { recordId: number; version: number; score: number; relation: string }
export const memoryVersions = (id: number, ctx: RunContext) =>
  governanceJson<MemoryVersion[]>(`/memory/governance/${id}/versions`, ctx)
export const memoryAccess = (row: MemoryEntry, visibility: string, audience: string, ctx: RunContext) =>
  governanceJson<void>(`/memory/governance/${row.recordId}/access`, ctx, 'PUT', { expectedVersion: row.version, visibility, audience })
export const searchMemory = (query: string, ctx: RunContext) =>
  governanceJson<MemoryHit[]>('/agent/memory/search', ctx, 'POST', { query })
export const setExtraction = (enabled: boolean, expectedGeneration: number, ctx: RunContext) =>
  governanceJson<void>('/memory/governance/extraction', ctx, 'PUT', { enabled, expectedGeneration })
export async function clearMemory(ctx: RunContext, tenant: string) {
  const count = clearedCount(await governanceJson('/memory/profile', ctx, 'DELETE'), tenant)
  return '已清除 ' + count + ' 条记忆'
}
