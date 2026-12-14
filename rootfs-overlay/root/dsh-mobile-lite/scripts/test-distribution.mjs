// Exercise the packed entry points with no DSH installation or network access.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import { createRequire, registerHooks } from 'node:module'
import os from 'node:os'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import vm from 'node:vm'

const workspace = path.resolve(import.meta.dirname, '..')
const temporary = fs.mkdtempDisposableSync(path.join(os.tmpdir(), 'mobile-lite-dist-'))
const root = fs.realpathSync(temporary.path)
const runtime = path.join(root, 'runtime')
const conversation = '@deepseek-ai/dsh-client-ui-conversation'
const packageRoot = path.join(runtime, 'node_modules', conversation)
const home = path.join(root, 'home')
const parser = 'vendor/typescript/typescript.cjs'
const hash = data => createHash('sha256').update(data).digest('hex')
const require = createRequire(import.meta.url)

// Minimal input for the real three-target transform. No writes to the live Host.
const input = `function InputBar() {
  const gate = useRef(null);
  const onToggleCommandMenu = () => {
    if (editor !== null) focusDraftEditor(editor, revealSelection);
    toggleCommandMenu(keyboard.caretSpan());
  };
  return <button onMouseDown={keepFocus} onClick={onToggleCommandMenu}></button>
}`
const editor = `function ComposerContentEditable() {
  useEffect(() => {
    const el = ref.current; if (editor === null || el === null) return;
    editor.setRootElement(el); return () => { editor.setRootElement(null) }
  })
}`
const originals = {
  'src/client/skeleton/InputBar.tsx': input,
  'src/client/input/editor/ComposerContentEditable.tsx': editor,
  'lib/client.js': input.replace('useRef', '(0,react.useRef)')
    .replace(/<button.*<\/button>/, '{onMouseDown:keepFocus,onClick:onToggleCommandMenu}') + '\n' + editor,
}
function write(file, value) {
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, value)
}
function checkOriginals() {
  for (const [file, value] of Object.entries(originals)) {
    assert.equal(fs.readFileSync(path.join(packageRoot, file), 'utf8'), value)
  }
}

async function activate(dir) {
  const routes = new Map()
  const published = []
  const host = await import(pathToFileURL(path.join(dir, 'lib/index.js')))
  host.apply({ inject(_keys, install) {
    install({
      profileContext: { installAnchor: path.join(runtime, 'package.json'), home, dir: root },
      clientModules: {
        clientPath: () => path.join(packageRoot, 'lib/client.js'),
        rebuilt: id => published.push(id),
      },
      effect: fn => fn(),
      webServer: { register(route) { routes.set(route.path, route); return () => routes.delete(route.path) } },
    })
  } })
  assert.equal(routes.size, 2)
  assert.equal(published.length, 4)
  const endpoint = '/plugins/dsh-mobile-lite/command-menu-focus'
  return {
    published,
    status: async () => (await routes.get(endpoint + '-status').resource()).json(),
    async toggle(enabled) {
      let code, body
      await routes.get(endpoint).handler({
        method: 'POST', headers: { 'content-type': 'application/json', 'x-dsh-mobile-lite-action': 'focus-protection' },
        async *[Symbol.asyncIterator]() { yield Buffer.from(JSON.stringify({ enabled })) },
      }, { writeHead(value) { code = value }, end(value) { body = JSON.parse(value) } })
      return { code, ...body }
    },
  }
}

function checkClient(dir) {
  const actions = [], handlers = new Map(), cleanups = []
  let clock = 1000, client, uploadObserver
  class Element {
    parentElement = null
    scrollWidth = 390
    clientWidth = 390
    hasAttribute(key) { return key === 'data-mobile-nav' || key === 'data-sidebar-collapsed' }
    removeAttribute() {}
    querySelector() { return null }
    closest(key) { return key === '[data-mobile-nav="frame"]' ? frame : null }
  }
  const frame = new Element(), target = new Element()
  target.parentElement = frame
  const events = { addEventListener() {}, removeEventListener() {} }
  const document = {
    body: new Element(), documentElement: new Element(), activeElement: null,
    head: { appendChild(style) { assert.equal(style.dataset.pluginCss, 'dsh-mobile-lite-styles') } },
    createElement: () => ({ dataset: {}, remove() {} }), querySelectorAll: () => [],
    querySelector(selector) {
      if (selector === '[data-mobile-nav="frame"]') return frame
      if (selector === '[data-sidebar-right-expand]') return { click: () => actions.push('files') }
      return null
    },
    addEventListener(type, fn) { handlers.set(type, fn) },
    removeEventListener(type) { handlers.delete(type) },
  }
  const window = {
    ...events, innerWidth: 390, matchMedia: () => ({ ...events, matches: true }), getSelection: () => null,
    __ModuleLoader__: { load({ factory }) { client = factory(id => { assert.equal(id, 'react'); return {} }) } },
  }
  vm.runInNewContext(fs.readFileSync(path.join(dir, 'lib/client.js'), 'utf8'), {
    window, document, Element, HTMLElement: Element, performance: { now: () => clock },
    getComputedStyle: () => ({ direction: 'ltr', overflowX: 'visible' }),
    setInterval: () => 1, clearInterval() {},
    MutationObserver: class { observe(el) { uploadObserver = el } disconnect() {} },
  })
  client.apply({ get() {}, effect(fn) { cleanups.push(fn()) }, layout: { toggleSidebar: () => actions.push('drawer') } })
  assert.equal(uploadObserver, document.body)
  for (const [from, to] of [[96, 250], [305, 130], [95, 101]]) {
    for (const [type, n] of [['pointerdown', 0], ['pointermove', 0.5], ['pointerup', 1]]) {
      handlers.get(type)({ target, pointerId: 1, pointerType: 'touch', clientX: from + (to - from) * n,
        clientY: 230, timeStamp: clock + 150 * n })
    }
    clock += 1000
  }
  assert.deepEqual(actions, ['drawer', 'files'])
  for (const dispose of cleanups.reverse()) dispose?.()
  assert.equal(handlers.size, 0)
}

try {
  const npm = (cwd, ...args) => execFileSync('npm', [...args, '--offline', '--ignore-scripts', '--no-audit', '--no-fund'], { cwd, encoding: 'utf8' })
  const [pack] = JSON.parse(npm(workspace, 'pack', '--json', '--pack-destination', root))
  for (const name of [parser, 'vendor/typescript/LICENSE.txt', 'vendor/typescript/ThirdPartyNoticeText.txt']) {
    assert.ok(pack.files.some(file => file.path === name), name)
  }
  assert.ok(!pack.files.some(file => /\.local\/|deployment\.json|originals\/|staged\/|node_modules\//.test(file.path)))
  write(path.join(root, 'package.json'), '{"private":true}')
  npm(root, 'install', '--legacy-peer-deps', '--omit=dev', path.join(root, pack.filename))
  const dir = path.join(root, 'node_modules', 'dsh-mobile-lite')
  const compiler = path.join(dir, parser)
  assert.ok(!fs.existsSync(path.join(root, 'node_modules/typescript')))
  console.log(`Packed ${pack.version}, ${pack.size} bytes, offline install OK`)
  write(path.join(runtime, 'package.json'), JSON.stringify({ name: '@deepseek-ai/dsh', version: 'test' }))
  write(path.join(packageRoot, 'package.json'), JSON.stringify({ name: conversation, version: 'test' }))
  for (const [file, value] of Object.entries(originals)) write(path.join(packageRoot, file), value)

  const incomplete = path.join(root, 'no-parser')
  fs.cpSync(dir, incomplete, { recursive: true, filter: src => path.basename(src) !== 'vendor' })
  const requests = []
  const hooks = registerHooks({ resolve(id, context, next) {
    if (id === 'typescript' || /\/typescript\.(js|cjs)$/.test(id)) requests.push(id)
    return next(id, context)
  } })
  const full = await activate(dir)
  assert.equal((await full.status()).enabled, false)
  assert.equal(require.cache[compiler], undefined)
  const missing = await activate(incomplete)
  assert.equal((await missing.status()).enabled, false)
  assert.deepEqual(requests, [])
  for (const scenario of ['missing', 'corrupt']) {
    if (scenario === 'corrupt') write(path.join(incomplete, parser), 'throw Error("unexpected execution")')
    const result = await missing.toggle(true)
    assert.equal(result.code, 409)
    assert.equal(result.enabled, false)
    assert.match(result.message, /TypeScript/)
    assert.equal(missing.published.length, 4)
    assert.ok(!fs.existsSync(home))
    checkOriginals()
    checkClient(incomplete)
    assert.deepEqual(requests, [])
    console.log(`${scenario} parser: isolated error, styles, upload observer, gestures and cleanup OK`)
  }
  fs.copyFileSync(compiler, path.join(incomplete, parser))
  assert.equal((await missing.toggle(true)).enabled, true)
  assert.equal((await missing.toggle(false)).enabled, false)
  checkOriginals()
  assert.equal((await full.toggle(true)).enabled, true)
  assert.equal((await full.status()).enabled, true)
  assert.equal((await full.toggle(true)).code, 200)
  assert.deepEqual(requests, [path.join(incomplete, parser), compiler])
  console.log('Retry and explicit enable OK, one private compiler load per copy')

  const cold = path.join(root, 'cold')
  fs.cpSync(dir, cold, { recursive: true, filter: src => path.basename(src) !== 'vendor' })
  const restarted = await activate(cold)
  assert.equal((await restarted.status()).enabled, true)
  const state = path.join(home, '.dsh-mobile-lite', hash(runtime).slice(0, 20), 'command-menu-focus')
  const manifest = path.join(state, 'deployment.json')
  const { files } = JSON.parse(fs.readFileSync(manifest, 'utf8'))
  const backup = path.join(state, files[0].backup)
  const original = fs.readFileSync(backup)
  fs.appendFileSync(backup, 'corrupt')
  assert.equal((await restarted.status()).enabled, null)
  assert.equal((await restarted.toggle(false)).code, 409)
  for (const file of files) assert.equal(hash(fs.readFileSync(path.join(packageRoot, file.relative))), file.after)
  fs.writeFileSync(backup, original)
  assert.equal((await restarted.toggle(false)).enabled, false)
  checkOriginals()
  assert.equal(requests.length, 2)
  console.log('Cold start without parser: status and byte-exact restore OK')

  // A legacy record can be adopted only by an explicit, verified activation.
  const legacy = path.join(dir, 'patches/command-menu-focus.local')
  const legacyFiles = files.map(({ relative, before, after, staged }) => {
    write(path.join(legacy, 'originals', relative), originals[relative])
    fs.copyFileSync(path.join(state, staged), path.join(packageRoot, relative))
    return { relative, before, after }
  })
  write(path.join(legacy, 'deployment.json'), JSON.stringify({ install: runtime, state: 'applied', files: legacyFiles }))
  assert.equal(path.dirname(fs.realpathSync(manifest)), state)
  fs.renameSync(manifest, path.join(state, 'previous.json'))
  assert.equal((await full.status()).retryEnabled, true)
  assert.equal((await full.toggle(false)).code, 409)
  assert.ok(!fs.existsSync(manifest))
  assert.equal((await full.toggle(true)).code, 200)
  assert.equal((await restarted.toggle(false)).code, 200)
  checkOriginals()
  hooks.deregister()
  console.log('Verified manual legacy migration and recovery OK')
} finally {
  assert.equal(fs.realpathSync(temporary.path), root)
  assert.equal(path.dirname(root), fs.realpathSync(os.tmpdir()))
  assert.ok(path.basename(root).startsWith('mobile-lite-dist-'))
  temporary.remove()
}
