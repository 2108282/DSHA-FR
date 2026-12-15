import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'

const bundle = readFileSync(new URL('../lib/client.js', import.meta.url), 'utf8')

function mount({ initialState, initialBackground = false, hasConnection = true, isLoopback = false } = {}) {
  let state = initialState
  let reconnects = 0
  const window = new EventTarget()
  const listeners = new Set()
  window.navigator = { onLine: true }
  if (initialBackground) window.__dshaQuickChatBackground = true
  const networkEvents = []
  for (const type of ['offline', 'online']) {
    window.addEventListener(type, () => { networkEvents.push(type) })
  }
  const connection = {
    isLoopback,
    state: {
      getSnapshot: () => state,
      subscribe(fn) { listeners.add(fn); return () => listeners.delete(fn) },
    },
    reconnect() {
      reconnects++
      state = 'connecting' // Mirrors the synchronous transition in ConnectionController.
    },
  }
  const cleanups = []
  const ctx = {
    effect(install) { cleanups.push(install()) },
    inject(keys, install) {
      assert.deepEqual(Array.from(keys), ['connection'])
      if (hasConnection) install(this)
    },
    get(key) {
      assert.equal(key, 'connection')
      return connection
    },
  }
  window.__ModuleLoader__ = {
    load({ factory }) {
      factory(() => { throw new Error('unexpected external runtime import') }).apply(ctx)
    },
  }
  runInNewContext(bundle, { window, Event, queueMicrotask })
  return {
    window,
    setState: next => { state = next; for (const fn of listeners) fn() },
    dispatch: type => {
      if (type === 'dsha:background') window.__dshaQuickChatBackground = true
      if (type === 'dsha:foreground') window.__dshaQuickChatBackground = false
      return window.dispatchEvent(new Event(type))
    },
    get reconnects() { return reconnects },
    networkEvents,
    dispose() { for (const cleanup of cleanups.reverse()) cleanup?.() },
  }
}

test('foreground does not interrupt healthy, connecting or not-yet-started connections', () => {
  for (const initialState of ['connected', 'connecting', undefined]) {
    const client = mount({ initialState })
    client.dispatch('dsha:foreground')
    assert.equal(client.reconnects, 0)
    client.dispose()
  }
})

test('background suspends the live carrier and foreground resumes once', () => {
  const client = mount({ initialState: 'connected' })
  client.dispatch('dsha:background')
  client.dispatch('dsha:background')
  assert.deepEqual(client.networkEvents, ['offline'])
  assert.equal(client.reconnects, 0)
  client.dispatch('dsha:foreground')
  client.dispatch('dsha:foreground')
  assert.deepEqual(client.networkEvents, ['offline', 'online'])
  assert.equal(client.reconnects, 1)
  client.dispose()
  client.dispatch('dsha:foreground')
  assert.equal(client.reconnects, 1)
})

test('a document installed after the native background transition suspends immediately', () => {
  const client = mount({ initialState: 'connected', initialBackground: true })
  assert.deepEqual(client.networkEvents, ['offline'])
  assert.equal(client.reconnects, 0)
  client.dispatch('dsha:foreground')
  assert.deepEqual(client.networkEvents, ['offline', 'online'])
  assert.equal(client.reconnects, 1)
  client.dispose()
})

test('a later Gateway start or network change cannot keep a hidden page connected', async () => {
  const client = mount({ initialBackground: true })
  client.setState('connecting')
  await Promise.resolve()
  assert.deepEqual(client.networkEvents, ['offline', 'offline'])
  client.setState('connected')
  client.dispatch('dsha:foreground')
  await Promise.resolve()
  assert.deepEqual(client.networkEvents, ['offline', 'offline', 'online'])
  client.dispose()
})

test('foreground respects a real network outage and ignores stale wakeups', () => {
  const client = mount({ initialState: 'disconnected', initialBackground: true })
  client.window.dispatchEvent(new Event('dsha:foreground'))
  client.window.navigator.onLine = false
  client.dispatch('dsha:foreground')
  assert.deepEqual(client.networkEvents, ['offline'])
  assert.equal(client.reconnects, 0)
  client.dispose()
})

test('the local Host can resume without an external network', () => {
  const client = mount({ initialBackground: true, isLoopback: true })
  client.window.navigator.onLine = false
  client.dispatch('dsha:foreground')
  assert.deepEqual(client.networkEvents, ['offline', 'online'])
  assert.equal(client.reconnects, 1)
  client.dispose()
})

test('a standalone foreground event recovers a disconnected client once', () => {
  const client = mount({ initialState: 'disconnected' })
  client.dispatch('dsha:foreground')
  client.dispatch('dsha:foreground')
  assert.equal(client.reconnects, 1)
  client.dispose()
})

test('a client without the connection service still installs the back dispatcher', () => {
  const client = mount({ hasConnection: false })
  assert.equal(typeof client.window.triggerMobileBack, 'function')
  client.dispatch('dsha:foreground')
  assert.equal(client.reconnects, 0)
  client.dispose()
  assert.equal(client.window.triggerMobileBack, undefined)
})
