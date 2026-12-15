import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'

const script = readFileSync(new URL('../app/src/main/assets/web-integration/quickchat-transport.js', import.meta.url), 'utf8')
const mux = 'wss://example.invalid/dsh/api/remote.mux'

class Socket extends EventTarget {
  readyState = 0
  close() {
    this.readyState = 3
    this.dispatchEvent(new Event('close'))
  }
}

function mount(window = new EventTarget()) {
  window.top ??= window
  runInNewContext(script, { window, WebSocket: Socket, URL })
  return window
}

test('background closes only this page’s connecting and open Gateway sockets', () => {
  const first = mount()
  const second = mount()
  const open = first.__DSH_TRANSPORT__.createWebSocket
  const connected = open(mux)
  connected.readyState = 1
  const pending = open(mux)
  const otherChannel = open('wss://example.invalid/another')
  const otherPage = second.__DSH_TRANSPORT__.createWebSocket(mux)
  first.__dshaQuickChatBackground = true
  first.dispatchEvent(new Event('dsha:background'))
  assert.equal(connected.readyState, 3)
  assert.equal(pending.readyState, 3)
  assert.equal(otherChannel.readyState, 0)
  assert.equal(otherPage.readyState, 0)
  assert.throws(() => open(mux), /background/)
  first.__dshaQuickChatBackground = false
  first.dispatchEvent(new Event('dsha:foreground'))
  assert.equal(open(mux).readyState, 0)
})

test('subframes and existing transport owners are left alone', () => {
  const frame = new EventTarget()
  frame.top = new EventTarget()
  assert.equal(mount(frame).__DSH_TRANSPORT__, undefined)
  const page = new EventTarget()
  const existing = {}
  page.__DSH_TRANSPORT__ = existing
  assert.equal(mount(page).__DSH_TRANSPORT__, existing)
})
