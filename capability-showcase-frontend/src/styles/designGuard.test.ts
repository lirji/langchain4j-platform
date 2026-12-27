// @vitest-environment node
import { createHash } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { afterEach, beforeEach, expect, it } from 'vitest'

// 使用项目外的临时样例，验证清理只会收紧历史声明，不能给不合规的新值增加豁免。
const digest = (text: string) => createHash('sha256').update(text).digest('hex')
const entry = digest('gap:8px').slice(0, 12)
const legacy = 'scripts/legacy-styles.json'
const css = 'src/page.css'
const tokens = ':root { --space-1: 4px }'
const sample = JSON.stringify({ [css]: { [entry]: 2 }, 'src/old.vue': { [entry]: 1 } })
let dir: string
const file = (name: string) => join(dir, name)
const run = (...args: string[]) => spawnSync(process.execPath, [resolve('scripts/check-design.mjs'), ...args], {
  cwd: dir, encoding: 'utf8',
})

beforeEach(() => {
  dir = mkdtempSync(join(tmpdir(), 'showcase-tokens-'))
  mkdirSync(file('scripts'))
  mkdirSync(file('src/styles'), { recursive: true })
  writeFileSync(file('src/styles/tokens.css'), tokens)
  writeFileSync(file('DESIGN.md'), 'tokens.css SHA256 ' + digest(tokens))
  writeFileSync(file(legacy), sample)
})
afterEach(() => rmSync(dir, { recursive: true, force: true }))

it('旧清单不减免违规项，全部迁移后才允许清理，回退同一声明仍报错', () => {
  writeFileSync(file(css), '.a { gap:8px } .b { gap:var(--space-1) }')
  expect(run().status).toBe(1)
  expect(run('--prune').status).toBe(1)
  expect(readFileSync(file(legacy), 'utf8')).toBe(sample)
  writeFileSync(file(css), '.a { gap:var(--space-1) }')
  expect(run().status).toBe(1)
  expect(run('--prune').status).toBe(0)
  expect(JSON.parse(readFileSync(file(legacy), 'utf8'))).toEqual({})
  expect(run().status).toBe(0)
  writeFileSync(file(css), '.a { gap:8px } .b { gap:8px }')
  expect(run().stderr).toContain('gap: 8px')
})

it.each([
  '.a { gap:6px }',
  '.a { width:VAR( --missing ) }',
  '.a { padding:var(--missing) }',
  '.a { padding:var( --missing ) }',
  '/* --missing: 1rem; */ .a { padding:var(--missing) }',
])('新增未登记值时拒绝更新历史记录 %s', source => {
  writeFileSync(file(css), source)
  expect(run('--prune').status).toBe(1)
  expect(readFileSync(file(legacy), 'utf8')).toBe(sample)
})

it('同一组件内的局部变量可以在另一个样式块中声明', () => {
  writeFileSync(file('src/page.vue'), '<style>.a { gap:var(--local) }</style><style>.b { --local : var(--space-1) }</style>')
  expect(run('--prune').status).toBe(0)
  expect(JSON.parse(readFileSync(file(legacy), 'utf8'))).toEqual({})
})
