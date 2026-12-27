import { readFileSync, readdirSync } from 'node:fs'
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
const errors = []
// 媒体条件由断点约定管理。检查声明值，包括简写、嵌套函数与局部变量，避免绕过全局尺度。
const size =
  /^(?:(?:min-|max-)?(?:width|height|inline-size|block-size)|(?:margin|padding|inset)(?:-.+)?|(?:row-|column-)?gap|border(?:-.+)?-radius|font(?:-size)?|flex(?:-basis)?|grid-template(?:-columns|-rows)?|top|bottom|left|right|column-width|--.+)$/
const literal = /(?:^|[^\w.-])-?(?:\d*\.)?\d+(?:px|r?em|pt|cm|mm)\b/i
const files = readdirSync('src', { recursive: true })
  .filter((f) => /\.(css|vue)$/.test(f))
  .map((f) => 'src/' + f.replaceAll('\\', '/'))
for (const file of files) {
  if (file === tokenFile) continue
  const input = read(file)
  const vue = file.endsWith('.vue')
  const styles = vue ? parse(input).descriptor.styles : [{ content: input }]
  const local = new Set()
  const declarations = []
  for (const style of styles) {
    postcss.parse(style.content, { from: file }).walkDecls((d) => {
      if (d.prop.startsWith('--')) local.add(d.prop)
      if (size.test(d.prop)) declarations.push([d, (style.loc?.start.line ?? 1) + d.source.start.line - 1])
    })
  }
  if (vue) {
    for (const [, , value] of input.matchAll(/\s(?:v-bind:|:)?style\s*=\s*(["'])([\s\S]*?)\1/g)) {
      for (const [, key] of value.matchAll(/['"]?(--[\w-]+)['"]?\s*:/g)) local.add(key)
      if (literal.test(value) && /margin|padding|inset|gap|width|height|size|radius|font|flex|grid|top|bottom|left|right|--/i.test(value))
        errors.push(file + ' 内联样式 ' + value)
    }
  }
  for (const [d, line] of declarations) {
    const at = file + ':' + line + ' '
    if (literal.test(d.value)) errors.push(at + d.prop + ': ' + d.value)
    for (const [, key] of d.value.matchAll(/var\(\s*(--[\w-]+)/g)) {
      if (!tokens.has(key) && !local.has(key)) errors.push(at + '未登记变量 ' + key)
    }
  }
}
if (errors.length) {
  console.error(errors.join('\n'))
  process.exitCode = 1
} else console.log('设计检查通过', files.length, '份组件与样式')
