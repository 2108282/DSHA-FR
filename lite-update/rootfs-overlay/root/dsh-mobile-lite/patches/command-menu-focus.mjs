// Match the live installation structurally. Stage by default; --apply deploys; --restore rolls back.
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { loadTypeScript } from './typescript.mjs'

// Manual CLI default only. Settings actions resolve the live DSH installation
// from profileContext.installAnchor and never gates on a version string.
export const install = '/usr/local/lib/node_modules/@deepseek-ai/dsh'
export const packageName = '@deepseek-ai/dsh-client-ui-conversation'
export const local = fileURLToPath(new URL('./command-menu-focus.local/', import.meta.url))
const relatives = ['src/client/skeleton/InputBar.tsx', 'lib/client.js', 'src/client/input/editor/ComposerContentEditable.tsx']
const marker = 'dsh-mobile-lite: command-menu-focus'
const rootMarker = 'dsh-mobile-lite: editor-root-focus'
export const mobileGate = `typeof document !== 'undefined' && typeof window !== 'undefined' && document.querySelector('style[data-plugin-css="dsh-mobile-lite-styles"]') !== null && window.matchMedia('(max-width: 1023px) and (pointer: coarse)').matches`
export const hash = value => crypto.createHash('sha256').update(value).digest('hex')

// Finish and verify a same-directory candidate before replacing the target.
// The lock serializes this script only; compare again immediately before rename.
export function atomicWriteChecked(target, content, expected) {
  const temporary = path.join(path.dirname(target), `.${path.basename(target)}.${process.pid}.${crypto.randomUUID()}.tmp`)
  let descriptor
  try {
    const mode = fs.statSync(target).mode & 0o777
    descriptor = fs.openSync(temporary, 'wx', mode)
    fs.writeFileSync(descriptor, content)
    fs.fchmodSync(descriptor, mode)
    fs.fsyncSync(descriptor)
    fs.closeSync(descriptor)
    descriptor = undefined
    if (hash(fs.readFileSync(temporary)) !== hash(content)) throw new Error(`Temporary write hash mismatch: ${target}`)
    if (hash(fs.readFileSync(target)) !== expected) throw new Error(`Target changed before write: ${target}`)
    fs.renameSync(temporary, target)
  } finally {
    if (descriptor !== undefined) fs.closeSync(descriptor)
    if (fs.existsSync(temporary)) fs.unlinkSync(temporary)
  }
}
export const writeChecked = atomicWriteChecked

export function parse(text, file) {
  const ts = loadTypeScript()
  const source = ts.createSourceFile(file, text, ts.ScriptTarget.Latest, true,
    file.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.JS)
  if (source.parseDiagnostics.length) throw new Error(`Syntax error: ${file}`)
  return source
}

export function findOne(root, predicate) {
  const ts = loadTypeScript()
  const matches = []
  const visit = node => { if (predicate(node)) matches.push(node); ts.forEachChild(node, visit) }
  visit(root)
  if (matches.length !== 1) throw new Error(`Expected one AST target; found ${matches.length}`)
  return matches[0]
}

export function transformCommandMenu(text, file) {
  if (text.includes(marker)) throw new Error(`Already patched without a matching deployment record: ${file}`)
  const ts = loadTypeScript()
  const source = parse(text, file)
  const js = file.endsWith('.js')
  const toggle = findOne(source, node => ts.isVariableDeclaration(node) && node.name.getText(source) === 'onToggleCommandMenu')
  const focus = findOne(toggle, node => ts.isIfStatement(node)
    && node.expression.getText(source).replace(/\s/g, '') === 'editor!==null'
    && node.thenStatement.getText(source).includes('focusDraftEditor(editor'))
  if (toggle.initializer.parameters.length !== 0) throw new Error('Unexpected launcher parameters')
  let owner = toggle.parent
  while (owner && !ts.isFunctionLike(owner)) owner = owner.parent
  if (!owner) throw new Error('Launcher function owner not found')
  const gate = findOne(owner, node => ts.isVariableDeclaration(node) && node.name.getText(source) === 'gate')
  if (!ts.isCallExpression(gate.initializer)) throw new Error('Unexpected InputBar ref hook')
  const useRef = gate.initializer.expression.getText(source)
  if (useRef !== (js ? '(0,react.useRef)' : 'useRef')) throw new Error('Unexpected InputBar ref binding')
  const types = js ? '' : ': MouseEvent<HTMLButtonElement>'
  const helpers = `/* ${marker} */
  const commandMenuPointerSpan = ${useRef}${js ? '' : '<{ start: number; end: number } | null>'}(null);
  const onCommandMenuPointerDown = (event${types})${js ? '' : ': void'} => {
    commandMenuPointerSpan.current = null;
    if (event.button !== 0 || !(${mobileGate})) return;
    commandMenuPointerSpan.current = keyboard?.caretSpan() ?? null;
    event.preventDefault();
    event.currentTarget.focus({ preventScroll: true });
  };
  `
  const clickPrelude = `const pointerSpan = commandMenuPointerSpan.current;
    commandMenuPointerSpan.current = null;
    const mobilePointer = event.detail !== 0 && (${mobileGate});
    `
  const edits = [
    [toggle.parent.parent.getStart(source), toggle.parent.parent.getStart(source), helpers],
    [toggle.initializer.parameters.pos, toggle.initializer.parameters.end, `event${types}`],
    [toggle.initializer.body.getStart(source) + 1, toggle.initializer.body.getStart(source) + 1, clickPrelude],
    [focus.getStart(source), focus.end,
      'if (mobilePointer) event.currentTarget.focus({ preventScroll: true }); else if (editor !== null) focusDraftEditor(editor, revealSelection);'],
  ]
  const span = findOne(toggle, node => ts.isCallExpression(node) && node.expression.getText(source) === 'keyboard.caretSpan')
  edits.push([span.getStart(source), span.end, 'mobilePointer ? (pointerSpan ?? keyboard.caretSpan()) : keyboard.caretSpan()'])

  const mouseHandler = `e => { if (${mobileGate}) { if (e.button !== 0) return; if (commandMenuPointerSpan.current === null) commandMenuPointerSpan.current = keyboard?.caretSpan() ?? null; e.preventDefault(); e.currentTarget.focus({ preventScroll: true }); } else keepFocus(e) }`
  if (js) {
    const button = findOne(source, node => ts.isObjectLiteralExpression(node)
      && node.properties.some(prop => ts.isPropertyAssignment(prop)
        && prop.name.getText(source) === 'onClick' && prop.initializer.getText(source) === 'onToggleCommandMenu'))
    const down = findOne(button, node => ts.isPropertyAssignment(node) && node.name.getText(source) === 'onMouseDown')
    if (down.initializer.getText(source) !== 'keepFocus') throw new Error('Unexpected launcher mousedown')
    edits.push([down.getStart(source), down.getStart(source), 'onPointerDown:onCommandMenuPointerDown,onPointerCancel:()=>{commandMenuPointerSpan.current=null},'])
    edits.push([down.initializer.getStart(source), down.initializer.end, mouseHandler])
  } else {
    const button = findOne(source, node => ts.isJsxOpeningElement(node) && node.tagName.getText(source) === 'button'
      && node.attributes.properties.some(attr => ts.isJsxAttribute(attr)
        && attr.name.getText(source) === 'onClick' && attr.initializer?.getText(source) === '{onToggleCommandMenu}'))
    const down = findOne(button, node => ts.isJsxAttribute(node) && node.name.getText(source) === 'onMouseDown')
    if (down.initializer?.getText(source) !== '{keepFocus}') throw new Error('Unexpected launcher mousedown')
    edits.push([down.getStart(source), down.getStart(source), 'onPointerDown={onCommandMenuPointerDown}\n                onPointerCancel={() => { commandMenuPointerSpan.current = null }}\n                '])
    edits.push([down.initializer.getStart(source), down.initializer.end, `{${mouseHandler}}`])
  }

  let result = text
  let previousStart = text.length
  for (const [start, end, replacement] of edits.sort((a, b) => b[0] - a[0])) {
    if (end > previousStart) throw new Error('Overlapping patch edits')
    result = result.slice(0, start) + replacement + result.slice(end)
    previousStart = start
  }
  parse(result, file)
  return result
}

// setRootElement synchronously reconciles a retained selection, outside normal
// editor.update transforms. Suppress that one reconciliation through the public
// editability API; never clear the model selection or change focus()/keymaps.
export function transformRootBinding(text, file) {
  const rootMarker = 'dsh-mobile-lite: editor-root-focus'
  if (text.includes(rootMarker)) throw new Error(`Already patched root binding: ${file}`)
  const ts = loadTypeScript()
  const source = parse(text, file)
  const owner = findOne(source, node => ts.isFunctionDeclaration(node)
    && node.name?.getText(source) === 'ComposerContentEditable')
  const bind = findOne(owner, node => ts.isCallExpression(node)
    && node.expression.getText(source) === 'editor.setRootElement'
    && node.arguments.length === 1 && node.arguments[0].getText(source) === 'el')
  const effect = bind.parent.parent
  if (!ts.isBlock(effect) || !ts.isArrowFunction(effect.parent)
    || effect.statements.length !== 4) throw new Error('Unexpected root binding lifecycle')
  const expected = '{const el = ref.current; if (editor === null || el === null) return; editor.setRootElement(el); return () => { editor.setRootElement(null) }}'
  const normalize = value => value.replace(/[\s;]/g, '')
  if (normalize(effect.getText(source)) !== normalize(expected)) {
    throw new Error('Root binding changed; refusing to replace lifecycle')
  }
  const replacement = `{
    /* ${rootMarker} */
    const el = ref.current;
    if (editor === null || el === null) return;
    if (${mobileGate}) {
      // The resident div can still belong to the previous Session's focus.
      if (el.ownerDocument.activeElement === el) el.blur();
      const wasEditable = editor.isEditable();
      editor.setEditable(false);
      try { editor.setRootElement(el); }
      finally { editor.setEditable(wasEditable); }
    } else {
      editor.setRootElement(el);
    }
    return () => {
      if ((${mobileGate}) && el.ownerDocument.activeElement === el) el.blur();
      editor.setRootElement(null);
    };
  }`
  const result = text.slice(0, effect.getStart(source)) + replacement + text.slice(effect.end)
  parse(result, file)
  return result
}

export function transform(text, file) {
  if (file.endsWith('ComposerContentEditable.tsx')) return transformRootBinding(text, file)
  const result = transformCommandMenu(text, file)
  return file.endsWith('.js') ? transformRootBinding(result, file) : result
}

function packageManifest(root, expectedName) {
  const manifest = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8'))
  if (manifest.name !== expectedName) throw new Error(`Expected ${expectedName} at ${root}; found ${manifest.name}`)
  return manifest
}

function resolveContext(options = {}) {
  const resolvedInstall = fs.realpathSync(options.installRoot ?? install)
  const dshManifest = packageManifest(resolvedInstall, '@deepseek-ai/dsh')
  const resolvedPackage = fs.realpathSync(options.packageRoot ?? path.join(resolvedInstall, 'node_modules', packageName))
  const targetManifest = packageManifest(resolvedPackage, packageName)
  const home = (process.env.DSH_HOME?.trim() || path.join(os.homedir(), '.dsh'))
  const stateDir = options.stateDir ?? path.join(home, '.dsh-mobile-lite', hash(resolvedInstall).slice(0, 20), 'command-menu-focus')
  return {
    installRoot: resolvedInstall,
    packageRoot: resolvedPackage,
    stateDir: path.resolve(stateDir),
    runtimeVersion: dshManifest.version,
    packageVersion: targetManifest.version,
    legacyStateDir: options.legacyStateDir ?? local,
  }
}

function resolveHostContext({ installAnchor, bundlePath, profileDir, home }) {
  if (typeof installAnchor !== 'string' || typeof bundlePath !== 'string'
    || typeof profileDir !== 'string' || typeof home !== 'string') {
    throw new Error('Host patch requires installAnchor, bundlePath, profileDir, and home')
  }
  const anchor = fs.realpathSync(installAnchor)
  if (path.basename(anchor) !== 'package.json') throw new Error('Unexpected DSH install anchor')
  const installRoot = path.dirname(anchor)
  const stateDir = path.join(home, '.dsh-mobile-lite', hash(installRoot).slice(0, 20), 'command-menu-focus')
  const context = resolveContext({ installRoot, stateDir })
  const servedBundle = fs.realpathSync(bundlePath)
  const expectedBundle = fs.realpathSync(path.join(context.packageRoot, 'lib/client.js'))
  if (servedBundle !== expectedBundle) throw new Error('The active conversation bundle is not the expected lib/client.js')
  return { ...context, profileDir: fs.realpathSync(profileDir) }
}

function manifestPath(context) { return path.join(context.stateDir, 'deployment.json') }

function validateRecord(record, context) {
  if (!record || !Array.isArray(record.files) || record.files.length !== relatives.length
    || !relatives.every((relative, i) => record.files[i]?.relative === relative)
    || record.install !== context.installRoot) {
    throw new Error('Deployment record does not match the resolved DSH targets')
  }
  if (record.format === 2 && (record.packageName !== packageName || record.packageRoot !== context.packageRoot)) {
    throw new Error('Deployment record belongs to a different conversation package')
  }
  if (record.format !== undefined && record.format !== 2) throw new Error(`Unsupported deployment record format: ${record.format}`)
  return record
}

function readManifest(context) {
  const file = manifestPath(context)
  if (!fs.existsSync(file)) return null
  return validateRecord(JSON.parse(fs.readFileSync(file, 'utf8')), context)
}

function backupPath(context, record, entry) {
  const relative = entry.backup ?? path.join('originals', entry.relative)
  const target = path.resolve(context.stateDir, relative)
  const fromState = path.relative(context.stateDir, target)
  if (fromState === '..' || fromState.startsWith(`..${path.sep}`) || path.isAbsolute(fromState)) {
    throw new Error(`Backup path escapes the state directory: ${relative}`)
  }
  const realRelative = path.relative(fs.realpathSync(context.stateDir), fs.realpathSync(target))
  if (realRelative === '..' || realRelative.startsWith(`..${path.sep}`) || path.isAbsolute(realRelative)) {
    throw new Error(`Backup symlink escapes the state directory: ${relative}`)
  }
  return target
}

// Legacy ownership is accepted only as a complete three-file deployment, never
// from a marker alone. Reads do not migrate, rewrite or remove the old backups.
function legacyDeployment(context) {
  const legacyContext = { ...context, stateDir: path.resolve(context.legacyStateDir) }
  if (!fs.existsSync(manifestPath(legacyContext))) return null
  const record = readManifest(legacyContext)
  if (record.format !== undefined || record.state !== 'applied') throw new Error('Legacy deployment is not an applied legacy record')
  const originals = record.files.map(entry => {
    const current = fs.readFileSync(path.join(context.packageRoot, entry.relative), 'utf8')
    const original = fs.readFileSync(backupPath(legacyContext, record, entry), 'utf8')
    if (hash(current) !== entry.after || hash(original) !== entry.before
      || transform(original, entry.relative) !== current) {
      throw new Error(`Legacy deployment ownership mismatch: ${entry.relative}`)
    }
    return original
  })
  return { context: legacyContext, record, originals }
}

function importLegacyDeployment(context) {
  if (fs.existsSync(manifestPath(context))) return // Never replace a new-format record.
  const patched = relatives.some(relative => hasPatchMarker(fs.readFileSync(path.join(context.packageRoot, relative), 'utf8'), relative))
  if (!patched) return
  const legacy = legacyDeployment(context)
  if (!legacy) return // buildPlan/restore will reject the unowned markers.
  const id = `legacy-${Date.now()}-${crypto.randomUUID()}`
  const files = legacy.record.files.map((entry, index) => {
    const backup = path.join('originals', id, entry.relative)
    const target = path.join(context.stateDir, backup)
    fs.mkdirSync(path.dirname(target), { recursive: true })
    fs.writeFileSync(target, legacy.originals[index], { flag: 'wx' })
    if (hash(fs.readFileSync(target)) !== entry.before) throw new Error(`Imported backup hash mismatch: ${entry.relative}`)
    return { relative: entry.relative, before: entry.before, after: entry.after, backup }
  })
  writeRecord(context, {
    format: 2, packageName, install: context.installRoot, packageRoot: context.packageRoot,
    runtimeVersion: context.runtimeVersion, packageVersion: context.packageVersion,
    state: 'applied', importedAt: new Date().toISOString(), legacyRecord: manifestPath(legacy.context), files,
  })
}

function hasPatchMarker(text, relative) {
  if (relative.endsWith('ComposerContentEditable.tsx')) return text.includes(rootMarker)
  if (relative.endsWith('.js')) return text.includes(marker) || text.includes(rootMarker)
  return text.includes(marker)
}

export function buildPlan(context = resolveContext()) {
  let record = readManifest(context)
  let recordContext = context
  if (!record && relatives.some(relative => hasPatchMarker(fs.readFileSync(path.join(context.packageRoot, relative), 'utf8'), relative))) {
    const legacy = legacyDeployment(context)
    if (legacy) { record = legacy.record; recordContext = legacy.context }
  }
  return relatives.map((relative, index) => {
    const target = path.join(context.packageRoot, relative)
    const current = fs.readFileSync(target, 'utf8')
    const expected = hash(current)
    let original = current
    if (hasPatchMarker(current, relative)) {
      const entry = record?.files[index]
      if (record?.state === 'restored' || !entry || expected !== entry.after) {
        throw new Error(`A patch marker is present without a matching owned deployment record: ${relative}`)
      }
      original = fs.readFileSync(backupPath(recordContext, record, entry), 'utf8')
      if (hash(original) !== entry.before) throw new Error(`Deployment backup hash mismatch: ${relative}`)
    }
    const result = transform(original, relative)
    return { relative, target, current, expected, original, result }
  })
}

export function installationLockPath(installRoot = install) {
  const canonicalRoot = fs.realpathSync(installRoot)
  return path.join(os.tmpdir(), `dsh-mobile-lite-command-menu-focus-${hash(canonicalRoot).slice(0, 20)}.lock`)
}

function withLock(context, operation) {
  const lockPath = installationLockPath(context.installRoot)
  const lock = fs.openSync(lockPath, 'wx')
  try {
    return operation()
  } finally {
    fs.closeSync(lock)
    fs.unlinkSync(lockPath)
  }
}

function writeRecord(context, record) {
  const target = manifestPath(context)
  const temporary = `${target}.${process.pid}.${crypto.randomUUID()}.tmp`
  try {
    const content = JSON.stringify(record, null, 2) + '\n'
    fs.writeFileSync(temporary, content, { flag: 'wx' })
    if (hash(fs.readFileSync(temporary)) !== hash(content)) throw new Error('Deployment record write hash mismatch')
    fs.renameSync(temporary, target)
  } finally {
    if (fs.existsSync(temporary)) fs.unlinkSync(temporary)
  }
}

function restore(context, record) {
  if (!record) throw new Error('No deployment record to restore')
  const plans = record.files.map(entry => {
    const target = path.join(context.packageRoot, entry.relative)
    const current = fs.readFileSync(target, 'utf8')
    const currentHash = hash(current)
    const original = fs.readFileSync(backupPath(context, record, entry), 'utf8')
    if (hash(original) !== entry.before || ![entry.before, entry.after].includes(currentHash)) {
      throw new Error(`Refusing to overwrite a changed target or backup: ${entry.relative}`)
    }
    return { target, original, current, currentHash, before: entry.before }
  })
  const written = []
  try {
    for (const plan of plans) {
      if (plan.currentHash !== plan.before) {
        writeChecked(plan.target, plan.original, plan.currentHash)
        written.push(plan)
      }
    }
    writeRecord(context, { ...record, state: 'restored', restoredAt: new Date().toISOString() })
  } catch (error) {
    const rollbackErrors = []
    for (const plan of written.reverse()) {
      try { writeChecked(plan.target, plan.current, plan.before) }
      catch (rollbackError) { rollbackErrors.push(rollbackError) }
    }
    if (rollbackErrors.length > 0) throw new AggregateError([error, ...rollbackErrors], 'Restore failed and rollback was incomplete')
    throw error
  }
  return { state: 'restored', changed: plans.some(plan => plan.currentHash !== plan.before), message: 'Original DSH files restored.' }
}

function archiveCurrentRecord(context, record, id) {
  if (!record) return undefined
  const destination = path.join(context.stateDir, 'history', `${id}.json`)
  fs.mkdirSync(path.dirname(destination), { recursive: true })
  fs.copyFileSync(manifestPath(context), destination, fs.constants.COPYFILE_EXCL)
  return path.relative(context.stateDir, destination)
}

function apply(context, record) {
  const plans = buildPlan(context)
  if (plans.every(plan => hash(plan.current) === hash(plan.result))) {
    return { state: 'active', changed: false, message: 'The original focus protection is already applied.' }
  }
  for (const plan of plans) {
    if (hash(fs.readFileSync(plan.target, 'utf8')) !== plan.expected) {
      throw new Error(`Target changed during preflight; refusing to write: ${plan.relative}`)
    }
  }
  const id = `${Date.now()}-${crypto.randomUUID()}`
  const backups = []
  const staged = []
  for (const plan of plans) {
    const backup = path.join(context.stateDir, 'originals', id, plan.relative)
    const candidate = path.join(context.stateDir, 'staged', id, plan.relative)
    fs.mkdirSync(path.dirname(backup), { recursive: true })
    fs.mkdirSync(path.dirname(candidate), { recursive: true })
    fs.writeFileSync(backup, plan.original, { flag: 'wx' })
    fs.writeFileSync(candidate, plan.result, { flag: 'wx' })
    backups.push(path.relative(context.stateDir, backup))
    staged.push(path.relative(context.stateDir, candidate))
  }
  const archivedRecord = archiveCurrentRecord(context, record, id)
  const manifest = {
    format: 2,
    packageName,
    install: context.installRoot,
    packageRoot: context.packageRoot,
    runtimeVersion: context.runtimeVersion,
    packageVersion: context.packageVersion,
    createdAt: new Date().toISOString(),
    ...(archivedRecord ? { previousRecord: archivedRecord } : {}),
    state: 'prepared',
    files: plans.map((plan, index) => ({
      relative: plan.relative,
      before: hash(plan.original),
      after: hash(plan.result),
      currentBeforeWrite: plan.expected,
      backup: backups[index],
      staged: staged[index],
    })),
  }
  writeRecord(context, manifest)
  const written = []
  try {
    for (const plan of plans) {
      writeChecked(plan.target, plan.result, plan.expected)
      written.push(plan)
    }
    writeRecord(context, { ...manifest, state: 'applied', appliedAt: new Date().toISOString() })
  } catch (error) {
    const rollbackErrors = []
    for (const plan of written.reverse()) {
      try {
        const currentHash = hash(fs.readFileSync(plan.target, 'utf8'))
        if (currentHash === hash(plan.result)) writeChecked(plan.target, plan.current, currentHash)
        else throw new Error(`Target changed during rollback: ${plan.relative}`)
      } catch (rollbackError) {
        rollbackErrors.push(rollbackError)
      }
    }
    writeRecord(context, {
      ...manifest,
      state: rollbackErrors.length === 0 ? 'rolled-back' : 'partial-failure',
      failure: error instanceof Error ? error.message : String(error),
      rollbackFailures: rollbackErrors.map(value => value instanceof Error ? value.message : String(value)),
    })
    if (rollbackErrors.length > 0) throw new AggregateError([error, ...rollbackErrors], 'Patch write failed and rollback was incomplete')
    throw error
  }
  return {
    state: 'active', changed: true, message: 'The original focus protection was applied to the current DSH bundle.',
  }
}

function runLocked(mode, context) {
  if (![undefined, '--apply', '--restore'].includes(mode)) throw new Error('Use no arguments, --apply, or --restore')
  // Validating an unowned legacy record requires replaying the AST transform.
  // Only explicit activation may import it, never a status read or a restore.
  if (mode === '--apply') importLegacyDeployment(context)
  const record = readManifest(context)
  if (mode === undefined) {
    const plans = buildPlan(context)
    const id = `${Date.now()}-${crypto.randomUUID()}`
    for (const plan of plans) {
      const staged = path.join(context.stateDir, 'staged', id, plan.relative)
      fs.mkdirSync(path.dirname(staged), { recursive: true })
      fs.writeFileSync(staged, plan.result)
    }
    console.log(`Staged ${plans.length} structurally matched files. Installed DSH files unchanged.`)
    return { state: 'staged', changed: false, message: 'Candidate files staged; installation unchanged.' }
  }
  const result = mode === '--restore' ? restore(context, record) : apply(context, record)
  console.log(result.message)
  return result
}

export function run(mode, options = {}) {
  const context = resolveContext(options)
  fs.mkdirSync(context.stateDir, { recursive: true })
  return withLock(context, () => runLocked(mode, context))
}

/** Called only by an explicit settings action. Paths come from DSH's live registry. */
export function applyForHost(options) {
  const context = resolveHostContext(options)
  loadTypeScript() // Fail before creating state, acquiring the lock or writing backups.
  fs.mkdirSync(context.stateDir, { recursive: true })
  return withLock(context, () => runLocked('--apply', context))
}

/** Read-only, including after a restart with an applied patch. The recorded
 * hashes cover the exact AST output and its original, without loading TS. */
export function statusForHost(options) {
  const context = resolveHostContext(options)
  const current = relatives.map(relative => fs.readFileSync(path.join(context.packageRoot, relative), 'utf8'))
  if (current.every((text, index) => !hasPatchMarker(text, relatives[index]))) {
    return { state: 'disabled', enabled: false, message: '未注入输入法保护。打开开关后应用。' }
  }
  const record = readManifest(context)
  if (!record && fs.existsSync(manifestPath({ stateDir: context.legacyStateDir }))) {
    return { state: 'failed', enabled: null, retryEnabled: true,
      message: '检测到旧版输入法保护记录。请点击“重试生效”验证并迁移备份，然后即可关闭保护。' }
  }
  if (record?.format !== 2 || record.state !== 'applied') {
    throw new Error('输入法保护缺少完整的部署记录，已停止操作。')
  }
  for (const [index, entry] of record.files.entries()) {
    const text = current[index]
    const complete = entry.relative.endsWith('.js')
      ? text.includes(marker) && text.includes(rootMarker)
      : hasPatchMarker(text, entry.relative)
    if (!complete || hash(text) !== entry.after
      || hash(fs.readFileSync(backupPath(context, record, entry))) !== entry.before) {
      throw new Error(`输入法保护文件或备份与部署记录不一致，已停止操作。${entry.relative}`)
    }
  }
  return { state: 'active', enabled: true, message: '输入法保护已注入宿主。' }
}

/** Only an explicit settings action restores the owned backup. */
export function restoreForHost(options) {
  const context = resolveHostContext(options)
  fs.mkdirSync(context.stateDir, { recursive: true })
  return withLock(context, () => {
    const status = statusForHost(options)
    if (status.enabled === null) throw new Error(status.message)
    if (!status.enabled) return { state: 'disabled', changed: false, message: status.message }
    return runLocked('--restore', context)
  })
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) run(process.argv[2])
