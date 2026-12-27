/** 只接受站内单斜杠绝对路径，防开放重定向和路径解析歧义。 */
export function sanitizeInternalPath(raw: unknown): string | null {
  if (typeof raw !== 'string' || !raw.startsWith('/') || raw.startsWith('//')) return null
  if (raw.includes('\\') || [...raw].some((character) => {
    const code = character.codePointAt(0) ?? 0
    return code <= 0x1f || code === 0x7f
  })) return null
  // 登录和注册自身不能再作为登录完成后的落点。
  if (/^\/(login|register)\/*(?:[?#]|$)/i.test(raw)) return null
  return raw
}

export function authLink(name: 'login' | 'register', raw: unknown) {
  const redirect = sanitizeInternalPath(raw)
  return redirect ? { name, query: { redirect } } : { name }
}
