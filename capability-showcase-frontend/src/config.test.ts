import { afterEach, expect, it, vi } from 'vitest'

afterEach(() => {
  vi.unstubAllEnvs()
  vi.resetModules()
})

it.each([
  [undefined, 'oidc', true],
  ['', 'oidc', true],
  ['invalid', 'oidc', true],
  ['oidc', 'oidc', true],
  ['dual', 'dual', true],
  ['apikey', 'apikey', false],
] as const)('VITE_AUTH_MODE=%s 时认证模式为 %s', async (input, mode, enabled) => {
  vi.stubEnv('VITE_AUTH_MODE', input)
  const config = await import('./config')
  expect(config.AUTH_MODE).toBe(mode)
  expect(config.OIDC_ENABLED).toBe(enabled)
})
