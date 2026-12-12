// Host endpoints + client transport checks; no DOM/React or device IME emulation.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import vm from 'node:vm'
import ts from '/usr/local/lib/node_modules/typescript/lib/typescript.js'
import * as patcher from './command-menu-focus.mjs'

let checks = 0
const check = async (label, run) => { await run(); console.log(`ok ${++checks} - ${label}`) }
function loadSource(relative, imports = {}, globals = {}) {
  const source = fs.readFileSync(new URL(relative, import.meta.url), 'utf8')
  const code = ts.transpileModule(source, { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS } }).outputText
  const exports = {}
  vm.runInNewContext(code, {
    exports, Response, URL, TextDecoder, ...globals,
    require: id => { assert.ok(Object.hasOwn(imports, id), `Unexpected import: ${id}`); return imports[id] },
  })
  return exports
}
const { apply } = loadSource('../src/index.ts', { '../patches/command-menu-focus.mjs': patcher })
const root = fs.mkdtempSync(path.join(os.tmpdir(), 'dsh-focus-settings-'))
try {
  const installRoot = path.join(root, 'runtime')
  const packageRoot = path.join(installRoot, 'node_modules', patcher.packageName)
  const home = path.join(root, 'home')
  const profileDir = path.join(home, 'profiles', 'test')
  const stateDir = path.join(home, '.dsh-mobile-lite', patcher.hash(installRoot).slice(0, 20), 'command-menu-focus')
  const originals = patcher.buildPlan()
  fs.mkdirSync(packageRoot, { recursive: true })
  fs.mkdirSync(profileDir, { recursive: true })
  fs.writeFileSync(path.join(installRoot, 'package.json'), JSON.stringify({ name: '@deepseek-ai/dsh', version: '99.0.0-test' }))
  fs.writeFileSync(path.join(packageRoot, 'package.json'), JSON.stringify({ name: patcher.packageName, version: '99.0.0-test' }))
  for (const plan of originals) {
    const target = path.join(packageRoot, plan.relative)
    fs.mkdirSync(path.dirname(target), { recursive: true })
    fs.writeFileSync(target, plan.original)
  }
  const routes = new Map()
  let dispose
  let published = 0
  const reconnectPublished = []
  let available = false
  let publicationAvailable = true
  apply({ inject(keys, install) {
    if (keys.length === 1) {
      assert.equal(keys[0], 'clientModules')
      install({ clientModules: { rebuilt: id => { reconnectPublished.push(id) } } })
      return
    }
    assert.deepEqual(Array.from(keys), ['clientModules', 'profileContext', 'webServer'])
    install({
      profileContext: { installAnchor: path.join(installRoot, 'package.json'), dir: profileDir, home },
      clientModules: {
        clientPath: () => available ? path.join(packageRoot, 'lib/client.js') : undefined,
        rebuilt: () => { published++; return publicationAvailable ? 'rev' : undefined },
      },
      webServer: { register(route) {
        assert.equal(route.auth, 'required')
        assert.ok(!routes.has(route.path))
        routes.set(route.path, route)
        return () => routes.delete(route.path)
      } },
      effect: install => { dispose = install() },
    })
  } })
  const statusRoute = routes.get('/plugins/dsh-mobile-lite/command-menu-focus-status')
  const actionRoute = routes.get('/plugins/dsh-mobile-lite/command-menu-focus')
  const readStatus = async () => (await statusRoute.resource()).json()
  const action = async (enabled, { method = 'POST', headers = {}, body = JSON.stringify({ enabled }) } = {}) => {
    let code, responseHeaders, text
    await actionRoute.handler({
      method,
      headers: {
        host: 'localhost:3080', origin: 'http://localhost:3080',
        'content-type': 'application/json', 'x-dsh-mobile-lite-action': 'focus-protection', ...headers,
      },
      async *[Symbol.asyncIterator]() { yield new TextEncoder().encode(body) },
    }, {
      writeHead: (status, value) => { code = status; responseHeaders = value },
      end: value => { text = value },
    })
    return { code, headers: responseHeaders, value: text ? JSON.parse(text) : undefined }
  }
  await check('activation and missing-module status perform no injection or publication', async () => {
    assert.deepEqual(reconnectPublished, [
      '@deepseek-ai/dsh-api-session-controller', '@deepseek-ai/dsh-client-ui-session',
      '@deepseek-ai/dsh-client-ui-model-selection', '@deepseek-ai/dsh-client-ui-permission-presets',
    ])
    assert.equal(routes.size, 2)
    assert.equal((await readStatus()).state, 'failed')
    assert.equal(published, 0)
    assert.equal(fs.existsSync(stateDir), false)
  })
  await check('late module availability is read on demand, with no graph/activation hook', async () => {
    available = true
    assert.equal((await readStatus()).enabled, false)
    assert.equal(fs.existsSync(stateDir), false)
    assert.equal(published, 0)
  })
  await check('GET/form/cross-origin/malformed action requests cannot mutate targets', async () => {
    assert.equal((await action(true, { method: 'GET' })).code, 405)
    assert.equal((await action(true, { headers: { 'content-type': 'text/plain' } })).code, 403)
    assert.equal((await action(true, { headers: { origin: 'https://foreign.invalid' } })).code, 403)
    assert.equal((await action(true, { headers: { 'x-dsh-mobile-lite-action': undefined } })).code, 403)
    assert.equal((await action(true, { body: '{"enabled":"true"}' })).code, 400)
    assert.equal((await action(true, { body: ' '.repeat(129) })).code, 400)
    assert.equal(fs.existsSync(stateDir), false)
    for (const plan of originals) assert.equal(fs.readFileSync(path.join(packageRoot, plan.relative), 'utf8'), plan.original)
  })
  await check('explicit enable injects all original transforms and publishes', async () => {
    const result = await action(true)
    assert.equal(result.code, 200)
    assert.equal(result.value.enabled, true)
    assert.match(result.value.message, /刷新/)
    assert.equal(published, 1)
    for (const plan of originals) assert.equal(fs.readFileSync(path.join(packageRoot, plan.relative), 'utf8'), plan.result)
  })
  await check('status remains read-only and repeated enable republishes without replacing backups', async () => {
    const record = fs.readFileSync(path.join(stateDir, 'deployment.json'), 'utf8')
    assert.equal((await readStatus()).enabled, true)
    assert.equal(published, 1)
    assert.equal((await action(true)).code, 200)
    assert.equal(published, 2)
    assert.equal(fs.readFileSync(path.join(stateDir, 'deployment.json'), 'utf8'), record)
  })
  await check('explicit disable restores all original bytes and publishes', async () => {
    const result = await action(false)
    assert.equal(result.code, 200)
    assert.equal(result.value.enabled, false)
    assert.equal(published, 3)
    for (const plan of originals) assert.equal(fs.readFileSync(path.join(packageRoot, plan.relative), 'utf8'), plan.original)
  })
  await check('publication failure preserves the truthful disk state and asks for retry', async () => {
    publicationAvailable = false
    const result = await action(true)
    assert.equal(result.code, 200)
    assert.equal(result.value.enabled, true)
    assert.match(result.value.message, /重试/)
    assert.equal(result.value.retryEnabled, true)
    assert.equal((await readStatus()).retryEnabled, true)
    publicationAvailable = true
    assert.equal((await action(result.value.retryEnabled)).value.retryEnabled, undefined)
    assert.equal((await readStatus()).retryEnabled, undefined)
  })
  await check('external target changes reject disable without overwriting any file', async () => {
    const target = path.join(packageRoot, originals[0].relative)
    fs.appendFileSync(target, '\n// external modification\n')
    const before = originals.map(plan => fs.readFileSync(path.join(packageRoot, plan.relative)))
    const result = await action(false)
    assert.equal(result.code, 409)
    assert.equal(result.value.enabled, null)
    for (const [index, plan] of originals.entries()) assert.deepEqual(fs.readFileSync(path.join(packageRoot, plan.relative)), before[index])
  })
  await check('plugin cleanup unregisters both endpoints', () => { dispose(); assert.equal(routes.size, 0) })

  let request
  let reply = { state: 'active', enabled: true, message: 'ok' }
  const { requestFocusProtection } = loadSource('../src/client/effects/focus-protection.ts', {}, {
    document: { baseURI: 'https://host.invalid/dsh/' },
    fetch: async (url, options) => { request = { url, options }; return { ok: true, json: async () => reply } },
  })
  await check('settings reads use GET, same-origin credentials and a base-relative URL', async () => {
    await requestFocusProtection()
    assert.equal(request.options.method, 'GET')
    assert.equal(request.options.credentials, 'same-origin')
    assert.equal(request.options.body, undefined)
    assert.equal(request.url.href, 'https://host.invalid/dsh/plugins/dsh-mobile-lite/command-menu-focus-status')
  })
  await check('only explicit boolean switch actions use POST', async () => {
    await requestFocusProtection(false)
    assert.equal(request.options.method, 'POST')
    assert.equal(request.options.body, '{"enabled":false}')
    assert.equal(request.options.headers['x-dsh-mobile-lite-action'], 'focus-protection')
  })
  await check('inconsistent or unauthenticated responses cannot be displayed as enabled', async () => {
    reply = { state: 'active', enabled: false, message: 'inconsistent' }
    await assert.rejects(() => requestFocusProtection(), /inconsistent/)
    reply = { message: 'authentication required' }
    await assert.rejects(() => requestFocusProtection(), /authentication required/)
  })
} finally {
  assert.ok(root.startsWith(path.join(os.tmpdir(), 'dsh-focus-settings-')))
  fs.rmSync(root, { recursive: true, force: true })
}
console.log(`Passed ${checks} focus settings checks. No rendered UI or Android IME verification.`)
