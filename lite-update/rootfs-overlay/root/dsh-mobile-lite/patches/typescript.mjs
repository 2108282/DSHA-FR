import { createRequire } from 'node:module'
import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'

// The plugin runs from a linked directory, a tarball or an offline Full image.
// Never resolve a compiler from the host's global or transitive dependencies.
const require = createRequire(import.meta.url)
const compiler = fileURLToPath(new URL('../vendor/typescript/typescript.cjs', import.meta.url))
const sha256 = '569177652966bd528c319171c7dd22860dbf72bde116cbc4f644f1d02bb12e39'
let cached

export function loadTypeScript() {
  if (cached) return cached
  try {
    const actual = createHash('sha256').update(readFileSync(compiler)).digest('hex')
    if (actual !== sha256) throw new Error('TypeScript checksum mismatch')
    const ts = require(compiler)
    if (ts.version !== '6.0.3' || typeof ts.createSourceFile !== 'function') throw new Error('Invalid TypeScript API')
    cached = ts
    return ts
  } catch (cause) {
    throw new Error('Mobile Lite 内置的 TypeScript 解析器缺失或损坏，请重新安装完整插件后重试。侧滑等其他功能仍可使用。', { cause })
  }
}
