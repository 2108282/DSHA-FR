// Execute the actual source/bundle handlers. These are unit checks, not a rendered-page test.
import assert from 'node:assert/strict'
import vm from 'node:vm'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import ts from '/usr/local/lib/node_modules/typescript/lib/typescript.js'
import {
  applyForHost, statusForHost, restoreForHost, buildPlan, findOne, parse, mobileGate, writeChecked, hash, installationLockPath, run,
  transformCommandMenu, transformRootBinding,
} from './command-menu-focus.mjs'

let checks = 0
const check = (name, fn) => { fn(); checks++; console.log(`ok ${checks} - ${name}`) }
const plans = buildPlan()
for (const { relative, original, result: combined } of plans.filter(plan => !plan.relative.endsWith('ComposerContentEditable.tsx'))) {
  const result = transformCommandMenu(original, relative)
  check(`${relative}: combined deployment preserves the command-menu patch`, () => {
    assert.equal(combined, relative.endsWith('.js') ? transformRootBinding(result, relative) : result)
  })
  const source = parse(result, relative)
  const toggle = findOne(source, node => ts.isVariableDeclaration(node) && node.name.getText(source) === 'onToggleCommandMenu')
  const js = relative.endsWith('.js')
  const button = findOne(source, node => js
    ? ts.isObjectLiteralExpression(node) && node.properties.some(p => ts.isPropertyAssignment(p) && p.name.getText(source) === 'onClick' && p.initializer.getText(source) === 'onToggleCommandMenu')
    : ts.isJsxOpeningElement(node) && node.tagName.getText(source) === 'button' && node.attributes.properties.some(p => ts.isJsxAttribute(p) && p.name.getText(source) === 'onClick' && p.initializer?.getText(source) === '{onToggleCommandMenu}'))
  const attribute = name => findOne(button, node => (js ? ts.isPropertyAssignment(node) : ts.isJsxAttribute(node)) && node.name.getText(source) === name)
  const codeOf = attribute => js ? attribute.initializer.getText(source) : attribute.initializer.expression.getText(source)
  const down = attribute('onMouseDown')
  const pointer = attribute('onPointerDown')
  const cancel = attribute('onPointerCancel')
  const downCode = codeOf(down)
  const toggleCode = toggle.initializer.getText(source)
  const press = findOne(source, node => ts.isVariableDeclaration(node) && node.name.getText(source) === 'onCommandMenuPointerDown')
  const ref = findOne(source, node => ts.isVariableDeclaration(node) && node.name.getText(source) === 'commandMenuPointerSpan')
  const executable = code => js ? code : ts.transpileModule(code, {
    fileName: 'handler.ts', compilerOptions: { target: ts.ScriptTarget.ES2022 },
  }).outputText

  function fixture({ plugin = true, mobile = true, editorPresent = true, keyboardPresent = true, focused = false, selection = { start: 3, end: 7 }, selectionAfterBlur = selection } = {}) {
    const calls = []
    const state = { active: focused ? 'editor' : 'outside', selection, open: false }
    const editor = editorPresent ? {} : null
    const pointerSpan = { current: null }
    const button = { focus(options) {
      assert.equal(options.preventScroll, true)
      calls.push('focusButton')
      state.active = 'button'
      state.selection = selectionAfterBlur
    } }
    const scope = {
      ...(js ? { react: { useRef: () => pointerSpan } } : { useRef: () => pointerSpan }),
      document: { querySelector: () => plugin ? {} : null },
      window: { matchMedia: query => { assert.equal(query, '(max-width: 1023px) and (pointer: coarse)'); return { matches: mobile } } },
      editor, revealSelection: () => {},
      keyboard: keyboardPresent ? { caretSpan: () => state.selection } : undefined,
      keepFocus: () => { calls.push('keepFocus'); if (editor) state.active = 'editor' },
      focusDraftEditor: actual => { assert.equal(actual, editor); calls.push('focusDraftEditor'); state.active = 'editor' },
      toggleCommandMenu: span => { calls.push(['toggle', span]); state.open = !state.open },
    }
    const handlers = vm.runInNewContext(executable(`${ref.parent.parent.getText(source)}\n${press.parent.parent.getText(source)}\n({ down: (${downCode}), pointer: (${codeOf(pointer)}), cancel: (${codeOf(cancel)}), toggle: (${toggleCode}) })`), scope)
    const event = (overrides = {}) => ({ detail: 1, button: 0, currentTarget: button, preventDefault() { calls.push('preventDefault') }, ...overrides })
    const tap = ({ pointer = true, mouse = true, detail = 1 } = {}) => {
      if (pointer) handlers.pointer(event())
      if (mouse) handlers.down(event())
      handlers.toggle(event({ detail }))
    }
    return { calls, state, pointerSpan, handlers, event, tap }
  }

  check(`${relative}: inserted hook uses the actual host React binding`, () => {
    assert.equal(ref.initializer.expression.getText(source), js ? '(0,react.useRef)' : 'useRef')
  })
  check(`${relative}: unfocused mobile pointer opens menu with focus on non-text button`, () => {
    const actual = fixture(); actual.tap()
    assert.equal(actual.state.active, 'button')
    assert.equal(actual.state.open, true)
    assert.equal(actual.calls.includes('focusDraftEditor'), false)
    assert.equal(actual.calls.includes('keepFocus'), false)
    assert.deepEqual(actual.calls.at(-1), ['toggle', { start: 3, end: 7 }])
  })
  check(`${relative}: retained editor focus moves away on pointerdown before click`, () => {
    const actual = fixture({ focused: true }); actual.handlers.pointer(actual.event())
    assert.equal(actual.state.active, 'button')
    assert.deepEqual(actual.calls, ['preventDefault', 'focusButton'])
    assert.deepEqual(actual.pointerSpan.current, { start: 3, end: 7 })
    assert.equal(actual.state.open, false)
  })
  check(`${relative}: pointer→mousedown→click preserves range captured before blur`, () => {
    const actual = fixture({ focused: true, selectionAfterBlur: { start: 99, end: 99 } }); actual.tap()
    assert.deepEqual(actual.calls.at(-1), ['toggle', { start: 3, end: 7 }])
    assert.equal(actual.pointerSpan.current, null)
  })
  for (const mouse of [true, false]) check(`${relative}: pointer tap works ${mouse ? 'with' : 'without'} compatibility mousedown`, () => {
    const actual = fixture({ focused: true }); actual.tap({ mouse })
    assert.equal(actual.state.active, 'button')
    assert.equal(actual.state.open, true)
  })
  check(`${relative}: mousedown-only fallback captures range before moving focus`, () => {
    const actual = fixture({ focused: true, selectionAfterBlur: { start: 99, end: 99 } }); actual.tap({ pointer: false })
    assert.deepEqual(actual.calls.at(-1), ['toggle', { start: 3, end: 7 }])
    assert.equal(actual.state.active, 'button')
  })
  check(`${relative}: click-only pointer fallback still moves focus off editor`, () => {
    const actual = fixture({ focused: true }); actual.tap({ pointer: false, mouse: false })
    assert.equal(actual.state.active, 'button')
    assert.equal(actual.state.open, true)
  })
  check(`${relative}: keyboard/assistive click keeps original editor navigation`, () => {
    const actual = fixture(); actual.tap({ pointer: false, mouse: false, detail: 0 })
    assert.equal(actual.state.active, 'editor')
    assert.deepEqual(actual.calls, ['focusDraftEditor', ['toggle', { start: 3, end: 7 }]])
  })
  for (const selection of [{ start: 0, end: 0 }, { start: 12, end: 12 }]) check(`${relative}: empty/end span ${selection.end} remains usable`, () => {
    const actual = fixture({ selection }); actual.tap()
    assert.deepEqual(actual.calls.at(-1), ['toggle', selection])
  })
  for (const [name, options] of [['desktop', { mobile: false }], ['disabled plugin', { plugin: false }]]) {
    check(`${relative}: ${name} retains both original focus paths`, () => {
      const actual = fixture(options); actual.tap()
      assert.equal(actual.state.active, 'editor')
      assert.deepEqual(actual.calls, ['keepFocus', 'focusDraftEditor', ['toggle', { start: 3, end: 7 }]])
    })
  }
  check(`${relative}: absent keyboard cannot open menu`, () => {
    const actual = fixture({ keyboardPresent: false }); actual.tap()
    assert.equal(actual.state.open, false)
    assert.equal(actual.pointerSpan.current, null)
  })
  check(`${relative}: absent editor keeps original null guard on keyboard activation`, () => {
    const actual = fixture({ editorPresent: false }); actual.tap({ pointer: false, mouse: false, detail: 0 })
    assert.equal(actual.calls.includes('focusDraftEditor'), false)
  })
  check(`${relative}: repeated tap toggles open/closed and refreshes insertion span`, () => {
    const actual = fixture(); actual.tap(); actual.state.selection = { start: 2, end: 2 }; actual.tap()
    assert.equal(actual.state.open, false)
    assert.deepEqual(actual.calls.at(-1), ['toggle', { start: 2, end: 2 }])
  })
  check(`${relative}: cancelled pointer clears snapshot; next keyboard click uses live range`, () => {
    const actual = fixture(); actual.handlers.pointer(actual.event()); actual.handlers.cancel()
    assert.equal(actual.pointerSpan.current, null)
    actual.state.selection = { start: 8, end: 8 }
    actual.tap({ pointer: false, mouse: false, detail: 0 })
    assert.deepEqual(actual.calls.at(-1), ['toggle', { start: 8, end: 8 }])
    assert.equal(actual.state.active, 'editor')
  })
  check(`${relative}: secondary pointer does not move focus or save a range`, () => {
    const actual = fixture({ focused: true }); actual.handlers.pointer(actual.event({ button: 2 })); actual.handlers.down(actual.event({ button: 2 }))
    assert.deepEqual(actual.calls, [])
    assert.equal(actual.pointerSpan.current, null)
  })
  check(`${relative}: all bytes outside the intended launcher edits are unchanged`, () => {
    const oldSource = parse(original, relative)
    const oldToggle = findOne(oldSource, node => ts.isVariableDeclaration(node) && node.name.getText(oldSource) === 'onToggleCommandMenu')
    const edits = [
      [result.indexOf('/* dsh-mobile-lite: command-menu-focus */'), toggle.parent.parent.getStart(source), ''],
      [toggle.initializer.getStart(source), toggle.initializer.end, oldToggle.initializer.getText(oldSource)],
      [pointer.getStart(source), down.getStart(source), ''],
      [down.initializer.getStart(source), down.initializer.end, js ? 'keepFocus' : '{keepFocus}'],
    ]
    let reverted = result
    for (const [start, end, text] of edits.sort((a, b) => b[0] - a[0])) reverted = reverted.slice(0, start) + text + reverted.slice(end)
    assert.equal(reverted, original)
  })
  if (js) check('patched browser bundle passes JavaScript parsing', () => { new vm.Script(result) })
  else check('patched TSX transpiles without syntax diagnostics', () => {
    const output = ts.transpileModule(result, { fileName: relative, compilerOptions: { jsx: ts.JsxEmit.ReactJSX, target: ts.ScriptTarget.ES2022 }, reportDiagnostics: true })
    assert.equal(output.diagnostics.filter(d => d.category === ts.DiagnosticCategory.Error).length, 0)
  })
}
check('mobile gate is safe outside a browser', () => assert.equal(vm.runInNewContext(mobileGate, {}), false))
// This existing runtime safeguard is what lets menu picks update an unfocused draft.
const runtime = fs.readFileSync('/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-client-ui-conversation/src/client/input/editor/runtime.ts', 'utf8')
check('installed editor retains its external-selection safeguard', () => {
  assert.match(runtime, /!root\.contains\(root\.ownerDocument\.activeElement\)/)
  assert.match(runtime, /\$addUpdateTag\(SKIP_DOM_SELECTION_TAG\)/)
})
const temporary = fs.mkdtempSync(path.join(os.tmpdir(), 'dsh-command-menu-'))
try {
  const file = path.join(temporary, 'target.txt')
  check('checked write refuses a target changed after preflight', () => {
    fs.writeFileSync(file, 'external change')
    assert.throws(() => writeChecked(file, 'patched', hash('original')), /Target changed before write/)
    assert.equal(fs.readFileSync(file, 'utf8'), 'external change')
  })
  check('checked write accepts an unchanged target', () => {
    writeChecked(file, 'patched', hash('external change'))
    assert.equal(fs.readFileSync(file, 'utf8'), 'patched')
  })
  check('partial temporary write leaves the target intact and cleans the temporary file', () => {
    const write = fs.writeFileSync
    fs.writeFileSync = (target, content, ...args) => {
      if (typeof target === 'number') {
        write(target, String(content).slice(0, 2), ...args)
        throw new Error('injected partial write')
      }
      return write(target, content, ...args)
    }
    try { assert.throws(() => writeChecked(file, 'replacement', hash('patched')), /injected partial write/) }
    finally { fs.writeFileSync = write }
    assert.equal(fs.readFileSync(file, 'utf8'), 'patched')
    assert.deepEqual(fs.readdirSync(temporary), ['target.txt'])
  })
} finally {
  fs.rmSync(temporary, { recursive: true })
}
check('deployment lock rejects a concurrent operation without touching targets', () => {
  const lockPath = installationLockPath()
  const lock = fs.openSync(lockPath, 'wx')
  try { assert.throws(() => run('--restore'), error => error.code === 'EEXIST') }
  finally { fs.closeSync(lock); fs.unlinkSync(lockPath) }
})

const installFixture = fs.mkdtempSync(path.join(os.tmpdir(), 'dsh-command-menu-install-'))
try {
  const installRoot = path.join(installFixture, 'runtime')
  const packageRoot = path.join(installRoot, 'node_modules', '@deepseek-ai', 'dsh-client-ui-conversation')
  const stateDir = path.join(installFixture, 'state')
  const home = path.join(installFixture, 'home')
  const profileDir = path.join(home, 'profiles', 'test')
  const hostStateDir = path.join(home, '.dsh-mobile-lite', hash(installRoot).slice(0, 20), 'command-menu-focus')
  const sourceRoot = '/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-client-ui-conversation'
  fs.mkdirSync(packageRoot, { recursive: true })
  fs.mkdirSync(profileDir, { recursive: true })
  fs.writeFileSync(path.join(installRoot, 'package.json'), JSON.stringify({ name: '@deepseek-ai/dsh', version: '99.0.0-test' }))
  fs.writeFileSync(path.join(packageRoot, 'package.json'), JSON.stringify({ name: '@deepseek-ai/dsh-client-ui-conversation', version: '99.0.0-test' }))
  const liveInstall = fs.realpathSync('/usr/local/lib/node_modules/@deepseek-ai/dsh')
  const liveHome = process.env.DSH_HOME?.trim() || path.join(os.homedir(), '.dsh')
  const liveState = path.join(liveHome, '.dsh-mobile-lite', hash(liveInstall).slice(0, 20), 'command-menu-focus')
  const liveManifestPath = path.join(liveState, 'deployment.json')
  const liveManifest = fs.existsSync(liveManifestPath) ? JSON.parse(fs.readFileSync(liveManifestPath, 'utf8')) : null
  const originalBytes = new Map()
  for (const relative of ['src/client/skeleton/InputBar.tsx', 'lib/client.js', 'src/client/input/editor/ComposerContentEditable.tsx']) {
    const liveEntry = liveManifest?.files?.find(entry => entry.relative === relative)
    const source = liveEntry?.backup === undefined
      ? fs.readFileSync(path.join(sourceRoot, relative))
      : fs.readFileSync(path.join(liveState, liveEntry.backup))
    const target = path.join(packageRoot, relative)
    fs.mkdirSync(path.dirname(target), { recursive: true })
    fs.writeFileSync(target, source)
    originalBytes.set(relative, source)
  }
  const options = { installRoot, packageRoot, stateDir }
  const hostOptions = {
    installAnchor: path.join(installRoot, 'package.json'),
    bundlePath: path.join(packageRoot, 'lib/client.js'), profileDir, home,
  }
  check('stage mode detects exact targets and leaves a different DSH version untouched', () => {
    assert.equal(run(undefined, options).state, 'staged')
    for (const [relative, bytes] of originalBytes) assert.deepEqual(fs.readFileSync(path.join(packageRoot, relative)), bytes)
  })
  check('second target partial write rolls back the first and leaves all original bytes intact', () => {
    const write = fs.writeFileSync
    let targetWrites = 0
    fs.writeFileSync = (target, content, ...args) => {
      if (typeof target === 'number' && ++targetWrites === 2) {
        write(target, String(content).slice(0, 128), ...args)
        throw new Error('injected second target partial write')
      }
      return write(target, content, ...args)
    }
    try { assert.throws(() => applyForHost(hostOptions), /injected second target partial write/) }
    finally { fs.writeFileSync = write }
    assert.equal(targetWrites, 3) // first replacement, second failure, first rollback
    for (const [relative, bytes] of originalBytes) assert.deepEqual(fs.readFileSync(path.join(packageRoot, relative)), bytes)
    const record = JSON.parse(fs.readFileSync(path.join(hostStateDir, 'deployment.json'), 'utf8'))
    assert.equal(record.state, 'rolled-back')
    assert.deepEqual(record.rollbackFailures, [])
  })
  check('final applied record failure rolls back all three targets', () => {
    const rename = fs.renameSync
    let injected = false
    fs.renameSync = (source, target) => {
      if (target === path.join(hostStateDir, 'deployment.json')
        && JSON.parse(fs.readFileSync(source, 'utf8')).state === 'applied') {
        injected = true
        throw new Error('injected final record failure')
      }
      return rename(source, target)
    }
    try { assert.throws(() => applyForHost(hostOptions), /injected final record failure/) }
    finally { fs.renameSync = rename }
    assert.equal(injected, true)
    for (const [relative, bytes] of originalBytes) assert.deepEqual(fs.readFileSync(path.join(packageRoot, relative)), bytes)
    assert.equal(JSON.parse(fs.readFileSync(path.join(hostStateDir, 'deployment.json'), 'utf8')).state, 'rolled-back')
  })
  check('explicit Host action applies the original transform without a version allowlist', () => {
    const result = applyForHost(hostOptions)
    assert.equal(result.state, 'active')
    assert.equal(result.changed, true)
    assert.match(fs.readFileSync(path.join(packageRoot, 'src/client/skeleton/InputBar.tsx'), 'utf8'), /dsh-mobile-lite: command-menu-focus/)
    assert.match(fs.readFileSync(path.join(packageRoot, 'src/client/input/editor/ComposerContentEditable.tsx'), 'utf8'), /dsh-mobile-lite: editor-root-focus/)
  })
  check('explicit Host action is idempotent and does not replace backups', () => {
    const backup = fs.readFileSync(path.join(home, '.dsh-mobile-lite', hash(installRoot).slice(0, 20), 'command-menu-focus', 'deployment.json'), 'utf8')
    assert.equal(applyForHost(hostOptions).changed, false)
    assert.equal(fs.readFileSync(path.join(home, '.dsh-mobile-lite', hash(installRoot).slice(0, 20), 'command-menu-focus', 'deployment.json'), 'utf8'), backup)
  })
  check('partial restore write rolls back earlier restored targets to their patched bytes', () => {
    const before = new Map([...originalBytes].map(([relative]) => [relative, fs.readFileSync(path.join(packageRoot, relative))]))
    const write = fs.writeFileSync
    let targetWrites = 0
    fs.writeFileSync = (target, content, ...args) => {
      if (typeof target === 'number' && ++targetWrites === 2) {
        write(target, String(content).slice(0, 128), ...args)
        throw new Error('injected partial restore write')
      }
      return write(target, content, ...args)
    }
    try { assert.throws(() => restoreForHost(hostOptions), /injected partial restore write/) }
    finally { fs.writeFileSync = write }
    assert.equal(targetWrites, 3)
    for (const [relative, bytes] of before) assert.deepEqual(fs.readFileSync(path.join(packageRoot, relative)), bytes)
    assert.equal(statusForHost(hostOptions).enabled, true)
  })
  check('restore recovers the exact original bytes for all three targets', () => {
    assert.equal(run('--restore', { ...options, stateDir: hostStateDir }).state, 'restored')
    for (const [relative, bytes] of originalBytes) assert.deepEqual(fs.readFileSync(path.join(packageRoot, relative)), bytes)
  })
  check('structural mismatch refuses the entire write plan', () => {
    const target = path.join(packageRoot, 'src/client/skeleton/InputBar.tsx')
    fs.writeFileSync(target, `${fs.readFileSync(target, 'utf8')}\nconst onToggleCommandMenu = () => {};\n`)
    const before = new Map([...originalBytes].map(([relative]) => [relative, fs.readFileSync(path.join(packageRoot, relative))]))
    assert.throws(() => run('--apply', options), /Expected one AST target/)
    for (const [relative, bytes] of before) assert.deepEqual(fs.readFileSync(path.join(packageRoot, relative)), bytes)
  })
  const legacyStateDir = path.join(installFixture, 'legacy')
  const importedStateDir = path.join(installFixture, 'imported')
  const legacyFiles = [...originalBytes].map(([relative, original]) => {
    const result = plans.find(plan => plan.relative === relative).result
    const backup = path.join(legacyStateDir, 'originals', relative)
    fs.mkdirSync(path.dirname(backup), { recursive: true })
    fs.writeFileSync(backup, original)
    fs.writeFileSync(path.join(packageRoot, relative), result)
    return { relative, before: hash(original), after: hash(result) }
  })
  const legacyRecord = { install: installRoot, state: 'applied', files: legacyFiles }
  fs.writeFileSync(path.join(legacyStateDir, 'deployment.json'), JSON.stringify(legacyRecord))
  const legacyOptions = { ...options, stateDir: importedStateDir, legacyStateDir }
  check('legacy import refuses one mismatched current target without creating a new record', () => {
    const target = path.join(packageRoot, legacyFiles[1].relative)
    const original = fs.readFileSync(target)
    fs.appendFileSync(target, '\n// external change\n')
    try { assert.throws(() => run('--apply', legacyOptions), /Legacy deployment ownership mismatch/) }
    finally { fs.writeFileSync(target, original) }
    assert.equal(fs.existsSync(path.join(importedStateDir, 'deployment.json')), false)
  })
  check('legacy import refuses a backup/hash mismatch without modifying targets', () => {
    const backup = path.join(legacyStateDir, 'originals', legacyFiles[0].relative)
    const original = fs.readFileSync(backup)
    fs.appendFileSync(backup, '\n// corrupt backup\n')
    try { assert.throws(() => run('--apply', legacyOptions), /Legacy deployment ownership mismatch/) }
    finally { fs.writeFileSync(backup, original) }
    assert.equal(fs.existsSync(path.join(importedStateDir, 'deployment.json')), false)
  })
  check('legacy import requires the precise transform even when current and after hashes agree', () => {
    const target = path.join(packageRoot, legacyFiles[1].relative)
    const original = fs.readFileSync(target)
    fs.appendFileSync(target, '\n// unrelated modification\n')
    const forged = structuredClone(legacyRecord)
    forged.files[1].after = hash(fs.readFileSync(target))
    fs.writeFileSync(path.join(legacyStateDir, 'deployment.json'), JSON.stringify(forged))
    try { assert.throws(() => run('--apply', legacyOptions), /Legacy deployment ownership mismatch/) }
    finally {
      fs.writeFileSync(target, original)
      fs.writeFileSync(path.join(legacyStateDir, 'deployment.json'), JSON.stringify(legacyRecord))
    }
    assert.equal(fs.existsSync(path.join(importedStateDir, 'deployment.json')), false)
  })
  check('strict legacy import copies original backups without changing legacy files or live targets', () => {
    const recordBytes = fs.readFileSync(path.join(legacyStateDir, 'deployment.json'))
    assert.equal(run('--apply', legacyOptions).changed, false)
    const imported = JSON.parse(fs.readFileSync(path.join(importedStateDir, 'deployment.json'), 'utf8'))
    assert.equal(imported.format, 2)
    for (const entry of imported.files) {
      assert.deepEqual(fs.readFileSync(path.join(importedStateDir, entry.backup)), originalBytes.get(entry.relative))
      assert.deepEqual(fs.readFileSync(path.join(legacyStateDir, 'originals', entry.relative)), originalBytes.get(entry.relative))
      assert.equal(hash(fs.readFileSync(path.join(packageRoot, entry.relative))), entry.after)
    }
    assert.deepEqual(fs.readFileSync(path.join(legacyStateDir, 'deployment.json')), recordBytes)
  })
  check('a current format2 record is never replaced by legacy import', () => {
    const current = fs.readFileSync(path.join(importedStateDir, 'deployment.json'))
    fs.writeFileSync(path.join(legacyStateDir, 'deployment.json'), '{}')
    assert.equal(run('--apply', legacyOptions).changed, false)
    assert.deepEqual(fs.readFileSync(path.join(importedStateDir, 'deployment.json')), current)
  })
} finally {
  fs.rmSync(installFixture, { recursive: true, force: true })
}
console.log(`Passed ${checks} checks. Device keyboard and menu insertion still require the running UI.`)
