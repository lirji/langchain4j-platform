import { readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import postcss from 'postcss'
import { parse } from 'vue/compiler-sfc'

const read = (path) => readFileSync(path, 'utf8')
const tokenFile = 'src/styles/tokens.css'
const tokenHash = createHash('sha256').update(read(tokenFile).replaceAll('\r\n', '\n')).digest('hex')
if (!read('DESIGN.md').includes('tokens.css SHA256 ' + tokenHash)) {
  throw new Error('令牌发生变化，请核实来源并同步 DESIGN.md 中的映射与 SHA256')
}
const tokens = new Set()
postcss.parse(read(tokenFile)).walkDecls(/^--/, (d) => tokens.add(d.prop))
const ledger = 'scripts/legacy-styles.json'
const original = JSON.parse(read(ledger))
const legacy = structuredClone(original)
const errors = []
const size =
  /^(?:(?:min-|max-)?(?:width|height|inline-size|block-size)|(?:margin|padding|inset)(?:-.+)?|(?:row-|column-)?gap|border(?:-.+)?-radius|font-size|flex-basis)$/
const literal = /(?:^|[^\w.-])-?(?:\d*\.)?\d+(?:px|r?em|pt|cm|mm)\b/i
const files = readdirSync('src', { recursive: true })
  .filter((f) => /\.(css|vue)$/.test(f))
  .map((f) => 'src/' + f.replaceAll('\\', '/'))
for (const file of files) {
  if (file === tokenFile) continue
  const input = read(file)
  const styles = file.endsWith('.vue') ? parse(input).descriptor.styles.map((s) => s.content) : [input]
  const found = []
  // 从真实声明中收集本文件的变量，不能让示例、注释或书写空格改变判定。
  const blocks = styles.map(css => postcss.parse(css, { from: file }))
  const local = new Set()
  for (const block of blocks) block.walkDecls(/^--/, d => { local.add(d.prop) })
  for (const block of blocks) {
    block.walkDecls((d) => {
      if (!size.test(d.prop)) return
      if (literal.test(d.value)) found.push(d.prop + ':' + d.value)
      for (const [, key] of d.value.matchAll(/var\(\s*(--[\w-]+)/gi)) {
        if (!tokens.has(key) && !local.has(key)) found.push('unknown ' + key)
      }
    })
  }
  if (file.endsWith('.vue')) {
    for (const [, value] of input.matchAll(/\s:?style="([^"]+)"/g)) {
      if (literal.test(value) && /margin|padding|gap|[wW]idth|[hH]eight|[rR]adius|font-?size/i.test(value))
        found.push(value)
    }
  }
  // 只扣减旧文件中已登记的同一声明；新文件没有豁免。
  const allowed = legacy[file] ?? {}
  for (const value of found) {
    const key = createHash('sha256').update(value).digest('hex').slice(0, 12)
    if (allowed[key] > 0) {
      allowed[key]--
    } else errors.push(file + ' ' + value)
  }
}
// 已迁移的声明仍留在清单时，同文件就能再次引入相同硬编码。普通检查只读，显式清理只保留本轮匹配项。
// 文件或声明顺序改变不重排清单。遇到新增未获准的值先失败，绝不把当前全部样式重新登记。
const unused = Object.values(legacy).flatMap(row => Object.values(row)).reduce((sum, count) => sum + count, 0)
if (unused && !errors.length) {
  if (process.argv.includes('--prune')) {
    const rows = []
    for (const [file, keys] of Object.entries(original)) {
      const entries = []
      for (const [key, count] of Object.entries(keys)) {
        const used = count - legacy[file][key]
        if (used > 0) entries.push(JSON.stringify(key) + ': ' + used)
      }
      if (!entries.length) continue
      rows.push('  ' + JSON.stringify(file) + ': {' + entries.join(', ') + '}')
    }
    writeFileSync(ledger, '{\n' + rows.join(',\n') + '\n}\n')
    console.log('移除已失效的历史样式豁免', unused, '条')
  } else {
    errors.push('历史样式清单有 ' + unused + ' 条未使用的豁免，请运行 npm run check:design -- --prune 并核对减少项')
  }
}
if (errors.length) {
  console.error(errors.join('\n'))
  process.exitCode = 1
} else console.log('设计检查通过', files.length, '份组件与样式')
