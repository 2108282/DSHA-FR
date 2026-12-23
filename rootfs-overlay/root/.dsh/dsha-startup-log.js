'use strict'

// Host-only startup diagnostics glue. It never changes official DSH modules.
// It writes [DSHA_STARTUP] JSON lines to the event file; start.sh forwards
// those lines to the APK startup page in real time.
const fs = require('node:fs')

const EVENT_FILE = '/root/.dsh/logs/startup-events.jsonl'
const MAX_ISSUES = 80
let issues = 0
let logDirReady = false

function safeText(value, max) {
  let text
  try {
    if (value instanceof Error) text = value.stack || value.message || String(value)
    else if (typeof value === 'string') text = value
    else text = String(value)
  } catch (e) {
    text = ''
  }
  text = text.replace(/\s+/g, ' ').trim()
  const limit = max || 1200
  return text.length > limit ? text.slice(0, limit) + '...' : text
}

function formatArgs(args) {
  if (!Array.isArray(args)) return safeText(args)
  const parts = []
  for (const arg of args) {
    if (arg instanceof Error) parts.push(arg.stack || arg.message || String(arg))
    else if (typeof arg === 'string') parts.push(arg)
    else {
      try { parts.push(JSON.stringify(arg)) } catch (e) { parts.push(String(arg)) }
    }
  }
  return parts.join(' ')
}

function emit(event) {
  try {
    if (!logDirReady) {
      fs.mkdirSync('/root/.dsh/logs', { recursive: true })
      logDirReady = true
    }
    fs.appendFileSync(EVENT_FILE, '[DSHA_STARTUP] ' + JSON.stringify(event) + '\n')
  } catch (e) {}
}

function stateOf(entry) {
  try {
    if (entry.disabled) return 'disabled'
    if (!entry.fiber) return 'failed'
    const names = { 0: 'pending', 1: 'loading', 2: 'active', 3: 'failed', 4: 'disposed', 5: 'unloading' }
    return names[entry.fiber.state] || 'unknown'
  } catch (e) {
    return 'failed'
  }
}

function missingServices(entry) {
  try {
    const fiber = entry.fiber
    if (!fiber || !fiber.inject) return []
    return Object.keys(fiber.inject).filter((name) => fiber.ctx.get(name) === undefined)
  } catch (e) {
    return []
  }
}

exports.name = 'dsha-startup-log'
exports.apply = function apply(ctx) {
  emit({ type: 'step', id: 'plugins', label: '加载 DSH 插件', status: 'running' })
  let disposeExporter = null
  const stopExporter = () => {
    if (!disposeExporter) return
    try { disposeExporter() } catch (e) {}
    disposeExporter = null
  }

  try {
    disposeExporter = ctx.logger.exporter({
      levels: { default: 2 },
      export: ({ name, type, args }) => {
        if (type !== 'warn' && type !== 'error') return
        if (issues >= MAX_ISSUES) {
          stopExporter()
          return
        }
        const message = safeText(formatArgs(args))
        if (!message) return
        issues += 1
        emit({ type: 'issue', plugin: safeText(name || 'dsh', 180), message })
        if (issues >= MAX_ISSUES) stopExporter()
      },
    })
  } catch (e) {}

  const loader = ctx.get('loader')
  if (!loader || typeof loader.await !== 'function') {
    stopExporter()
    emit({ type: 'step', id: 'plugins', label: '加载 DSH 插件', status: 'fail', message: 'loader 服务不可用' })
    return
  }

  Promise.resolve(loader.await()).then(() => {
    stopExporter()
    let entries = []
    try { entries = [...loader.entries()] } catch (e) {}
    let active = 0
    const failed = []
    for (const entry of entries) {
      const state = stateOf(entry)
      if (state === 'active') active += 1
      if (state !== 'active' && state !== 'disabled') {
        failed.push({
          id: safeText(entry.id || '', 200),
          name: safeText(entry.options && entry.options.name || entry.id || '', 200),
          state,
          missing: missingServices(entry).map((name) => safeText(name, 120)),
        })
      }
    }
    if (failed.length > 0) {
      for (const item of failed.slice(0, 20)) {
        const detail = '插件状态 ' + item.state + (item.missing.length > 0 ? '，缺少服务: ' + item.missing.join(', ') : '')
        emit({ type: 'issue', plugin: item.name || item.id || 'unknown', message: safeText(detail) })
      }
      const names = failed.slice(0, 5).map((item) => item.name || item.id || 'unknown').join(', ')
      emit({
        type: 'step',
        id: 'plugins',
        label: '加载 DSH 插件',
        status: 'fail',
        message: safeText(failed.length + ' 个插件未正常激活: ' + names),
      })
    } else {
      emit({
        type: 'step',
        id: 'plugins',
        label: '加载 DSH 插件',
        status: 'ok',
        message: safeText('已激活 ' + active + ' 个插件'),
      })
    }
  }).catch((error) => {
    stopExporter()
    emit({
      type: 'step',
      id: 'plugins',
      label: '加载 DSH 插件',
      status: 'fail',
      message: safeText(error && error.message || error || '插件加载失败'),
    })
  })
}
