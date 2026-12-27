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
const legacy = JSON.parse(read('scripts/legacy-styles.json'))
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
  for (const css of styles) {
    postcss.parse(css, { from: file }).walkDecls((d) => {
      if (!size.test(d.prop)) return
      if (literal.test(d.value)) found.push(d.prop + ':' + d.value)
      for (const [, key] of d.value.matchAll(/var\((--[\w-]+)/g)) {
        if (!tokens.has(key) && !input.includes(key + ':')) found.push('unknown ' + key)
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
      if (!allowed[key]) delete allowed[key]
    }
    else errors.push(file + ' ' + value)
  }
}
if (errors.length) {
  console.error(errors.join('\n'))
  process.exitCode = 1
} else console.log('设计检查通过', files.length, '份组件与样式')
