// 在可信服务端调用，凭据从运行环境注入。禁止向浏览器下发应用密钥。
// 示例 await invoke({gateway, appId, token, key, question})
export async function invoke({ gateway, appId, token, key, question, signal }) {
  const url = new URL(gateway)
  if (
    url.protocol !== 'https:' &&
    !(url.protocol === 'http:' && ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname))
  ) {
    throw new Error('网关需要 HTTPS')
  }
  if (!/^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(appId) || !token || !key || !question?.trim()) {
    throw new Error('缺少有效的应用 ID、登录令牌、应用密钥或问题')
  }
  const response = await fetch(new URL('/chat/workspace/invoke/' + appId, url), {
    method: 'POST',
    redirect: 'error',
    signal: signal ?? AbortSignal.timeout(60000),
    headers: {
      'Content-Type': 'application/json',
      Authorization: 'Bearer ' + token,
      'X-Application-Key': key,
    },
    body: JSON.stringify({ question }),
  })
  // 外部调用可能已产生费用，不自动重试。
  if (!response.ok) throw new Error('应用调用失败 HTTP ' + response.status)
  return response.json()
}
