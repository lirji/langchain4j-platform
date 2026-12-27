import type { DocumentSnapshot } from '../types/api'

// 文档列表与通用能力页使用相同的版本条件。保留原始时间精度，避免覆盖上传后误删新版本。
export function assertDocumentSnapshot(document: DocumentSnapshot) {
  const { docId, version, uploadedAt } = document
  if (!docId || !Number.isSafeInteger(version) || version < 1 || typeof uploadedAt !== 'string' || !uploadedAt.trim()) {
    throw new Error('文档版本信息不完整，未发送删除请求。')
  }
}

export function documentDeleteQuery(document: DocumentSnapshot, shared = false) {
  assertDocumentSnapshot(document)
  const { version, uploadedAt } = document
  const params = new URLSearchParams()
  if (shared) params.set('visibility', 'public')
  params.set('expectedVersion', String(version))
  params.set('expectedUploadedAt', uploadedAt)
  return params
}

export function checkDocumentDeleted(receipt: unknown, docId: string) {
  if (!receipt || typeof receipt !== 'object' || 'error' in receipt ||
      !('docId' in receipt) || receipt.docId !== docId ||
      !('deleted' in receipt) || receipt.deleted !== true) {
    throw new Error('未收到与该文档匹配的删除回执。')
  }
}
