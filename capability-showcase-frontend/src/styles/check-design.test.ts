// @vitest-environment node
import { spawnSync } from 'node:child_process'
import { copyFileSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { expect, it } from 'vitest'

function check(component: string) {
  const cwd = mkdtempSync(join(tmpdir(), 'workspace-design-'))
  try {
    mkdirSync(join(cwd, 'src/styles'), { recursive: true })
    for (const file of ['DESIGN.md', 'src/styles/tokens.css']) copyFileSync(file, join(cwd, file))
    writeFileSync(join(cwd, 'src/Drawer.vue'), component)
    return spawnSync(process.execPath, [resolve('scripts/check-design.mjs')], { cwd, encoding: 'utf8' })
  } finally {
    rmSync(cwd, { recursive: true, force: true })
  }
}

it('允许令牌、本地层级和断点条件，无需读取历史清单', () => {
  const result = check(`
    <template><div :style="{ '--depth': depth }" /></template>
    <style scoped>
      @media (max-width: 640px) {
        div { --indent: var(--space-3); padding-left: calc(var(--depth) * var(--indent)); }
      }
    </style>`)
  expect(result.status, result.stderr).toBe(0)
})

it('历史文件、局部变量、栅格和内联样式都不能绕过尺寸检查', () => {
  const result = check(`
    <template><div :style="{ marginTop: '18px' }" /></template>
    <style scoped>
      div {
        padding: 0 22px 24px;
        --offset: 9px;
        left: calc(100% - 3px);
        grid-template-columns: minmax(125px, 1fr);
        flex: 0 1 3rem;
        min-width: var(--unknown-width);
      }
    </style>`)
  expect(result.status).toBe(1)
  for (const match of ['18px', '22px', '9px', '3px', '125px', '3rem', '--unknown-width'])
    expect(result.stderr).toContain(match)
})
