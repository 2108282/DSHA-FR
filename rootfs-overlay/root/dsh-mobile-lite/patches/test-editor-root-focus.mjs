// Lifecycle unit checks of the actual TSX and deployed-bundle effect callbacks.
// Test doubles expose the focus-sensitive reconciliation boundary; no rendered
// React, Android IME, or browser selection behavior is claimed by this suite.
import assert from 'node:assert/strict'
import vm from 'node:vm'
import ts from '/usr/local/lib/node_modules/typescript/lib/typescript.js'
import { buildPlan, findOne, parse, transformCommandMenu } from './command-menu-focus.mjs'

let checks = 0
const check = (name, fn) => { fn(); checks++; console.log(`ok ${checks} - ${name}`) }
for (const plan of buildPlan().filter(plan => !plan.relative.endsWith('InputBar.tsx'))) {
  const { relative, original, result } = plan
  const source = parse(result, relative)
  const owner = findOne(source, node => ts.isFunctionDeclaration(node)
    && node.name?.getText(source) === 'ComposerContentEditable')
  const effect = findOne(owner, node => ts.isArrowFunction(node)
    && ts.isBlock(node.body) && node.body.getText(source).includes('editor-root-focus'))
  const executable = code => relative.endsWith('.js') ? code : ts.transpileModule(code, {
    fileName: 'effect.ts', compilerOptions: { target: ts.ScriptTarget.ES2022 },
  }).outputText

  function fixture({ plugin = true, mobile = true, focused = false, editable = true, missingEditor = false, missingRoot = false, throwBinding = false } = {}) {
    const calls = []
    const outside = {}
    const doc = { activeElement: outside, querySelector: () => plugin ? {} : null }
    const el = { ownerDocument: doc, blur() { calls.push('blur'); doc.activeElement = outside } }
    if (focused) doc.activeElement = el
    // These stand for the editor's retained model and are never rewritten by
    // the effect. A reconciliation is allowed to sync DOM selection only while editable.
    const model = { draft: 'retained draft', range: [2, 8], history: {} }
    const state = { editable, root: null, selectionSyncs: 0 }
    const editor = {
      isEditable: () => state.editable,
      setEditable(value) { calls.push(['editable', value]); state.editable = value },
      setRootElement(root) {
        calls.push(root === null ? 'detach' : 'attach')
        if (root !== null && throwBinding) throw new Error('binding failed')
        state.root = root
        if (root !== null && state.editable) state.selectionSyncs++
      },
      model,
    }
    const context = { editor: missingEditor ? null : editor, ref: { current: missingRoot ? null : el }, document: doc,
      window: { matchMedia: query => { assert.equal(query, '(max-width: 1023px) and (pointer: coarse)'); return { matches: mobile } } } }
    const runEffect = vm.runInNewContext(executable(`(${effect.getText(source)})`), context)
    return { runEffect, state, calls, editor, model, el, doc, outside,
      setPlugin(value) { plugin = value }, setMobile(value) { mobile = value } }
  }

  check(`${relative}: retained selection mounts without DOM-selection reconciliation`, () => {
    const f = fixture(); const model = f.editor.model
    const cleanup = f.runEffect()
    assert.equal(f.state.root, f.el)
    assert.equal(f.state.selectionSyncs, 0)
    assert.equal(f.state.editable, true)
    assert.equal(f.editor.model, model)
    assert.deepEqual(f.model, { draft: 'retained draft', range: [2, 8], history: {} })
    assert.deepEqual(f.calls, [['editable', false], 'attach', ['editable', true]])
    cleanup(); assert.equal(f.state.root, null)
  })
  check(`${relative}: resident focused input blurs before attaching the next Session`, () => {
    const f = fixture({ focused: true }); f.runEffect()
    assert.equal(f.calls[0], 'blur')
    assert.equal(f.doc.activeElement, f.outside)
    assert.equal(f.state.selectionSyncs, 0)
  })
  check(`${relative}: focused departing input blurs before detach`, () => {
    const f = fixture(); const cleanup = f.runEffect(); f.calls.length = 0
    f.doc.activeElement = f.el; cleanup()
    assert.deepEqual(f.calls, ['blur', 'detach'])
  })
  check(`${relative}: mount and detach leave another control's focus alone`, () => {
    const f = fixture(); const cleanup = f.runEffect(); cleanup()
    assert.equal(f.calls.includes('blur'), false)
    assert.equal(f.doc.activeElement, f.outside)
  })
  check(`${relative}: read-only editor remains read-only after binding`, () => {
    const f = fixture({ editable: false }); f.runEffect()
    assert.equal(f.state.editable, false)
    assert.equal(f.state.selectionSyncs, 0)
  })
  check(`${relative}: failed binding restores editability before rethrowing`, () => {
    const f = fixture({ throwBinding: true })
    assert.throws(f.runEffect, /binding failed/)
    assert.equal(f.state.editable, true)
  })
  for (const options of [{ mobile: false }, { plugin: false }]) check(`${relative}: ${options.mobile === false ? 'desktop' : 'disabled plugin'} keeps original lifecycle`, () => {
    const f = fixture({ ...options, focused: true }); const cleanup = f.runEffect(); cleanup()
    assert.deepEqual(f.calls, ['attach', 'detach'])
    assert.equal(f.state.selectionSyncs, 1)
    assert.equal(f.doc.activeElement, f.el)
  })
  for (const options of [{ missingEditor: true }, { missingRoot: true }]) check(`${relative}: missing editor/root is inert`, () => {
    const f = fixture(options); assert.equal(f.runEffect(), undefined)
    assert.deepEqual(f.calls, [])
  })
  check(`${relative}: repeated Session rebinds stay quiet and restore editability`, () => {
    const f = fixture(); for (let i = 0; i < 3; i++) { const cleanup = f.runEffect(); f.doc.activeElement = f.el; cleanup() }
    assert.equal(f.state.selectionSyncs, 0)
    assert.equal(f.state.editable, true)
    assert.equal(f.state.root, null)
  })
  check(`${relative}: detach gate reads current plugin and breakpoint state`, () => {
    for (const disable of ['setPlugin', 'setMobile']) {
      const f = fixture(); const cleanup = f.runEffect(); f.calls.length = 0
      f.doc.activeElement = f.el; f[disable](false); cleanup()
      assert.deepEqual(f.calls, ['detach'])
    }
  })
  check(`${relative}: explicit user focus and editable-prop effects are untouched`, () => {
    const baseline = relative.endsWith('.js') ? transformCommandMenu(original, relative) : original
    const before = parse(baseline, relative)
    const previousOwner = findOne(before, node => ts.isFunctionDeclaration(node)
      && node.name?.getText(before) === 'ComposerContentEditable')
    const oldEffect = findOne(previousOwner, node => ts.isArrowFunction(node)
      && ts.isBlock(node.body) && node.body.getText(before).includes('editor.setRootElement(el)'))
    const reverted = result.slice(0, effect.body.getStart(source)) + oldEffect.body.getText(before) + result.slice(effect.body.end)
    assert.equal(reverted, baseline)
    assert.equal(effect.parent.arguments[1].getText(source), '[editor]')
  })
  check(`${relative}: lifecycle syntax is valid`, () => {
    if (relative.endsWith('.js')) new vm.Script(result)
    else assert.equal(ts.transpileModule(result, { fileName: relative, compilerOptions: { jsx: ts.JsxEmit.ReactJSX }, reportDiagnostics: true }).diagnostics.length, 0)
  })
}
console.log(`Passed ${checks} lifecycle checks. Android keyboard behavior requires the running phone UI.`)
