import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'

const bundle = readFileSync(new URL('../lib/client.js', import.meta.url), 'utf8')

function createMockElement({ tag = 'div', attrs = {}, parent = null, style = {}, rects = 1, onClick } = {}) {
  const el = {
    tagName: tag.toUpperCase(),
    parentElement: parent,
    attrs: { ...attrs },
    style: { display: 'inline-flex', visibility: 'visible', ...style },
    clicked: 0,
    hasAttribute(name) { return Object.prototype.hasOwnProperty.call(this.attrs, name) && this.attrs[name] !== false && this.attrs[name] !== undefined },
    getAttribute(name) { return this.hasAttribute(name) ? String(this.attrs[name]) : null },
    setAttribute(name, value) { this.attrs[name] = value },
    removeAttribute(name) { delete this.attrs[name] },
    matches(single) {
      const s = single.trim()
      if (!s) return false
      const tagMatch = s.match(/^[a-zA-Z0-9-]+/)
      if (tagMatch && this.tagName.toLowerCase() !== tagMatch[0].toLowerCase()) return false
      for (const m of s.matchAll(/\[([^\]=~*^$|]+)(?:([*^$]?=)"([^"]*)")?\]/g)) {
        const [, attr, op, val] = m
        if (!op) {
          if (!this.hasAttribute(attr)) return false
        } else {
          const actual = this.getAttribute(attr)
          if (actual === null) return false
          if (op === '=' && actual !== val) return false
          if (op === '*=' && !actual.includes(val)) return false
          if (op === '^=' && !actual.startsWith(val)) return false
          if (op === '$=' && !actual.endsWith(val)) return false
        }
      }
      return true
    },
    closest(selector) {
      const parts = selector.split(',').map(p => p.trim())
      let cur = this
      while (cur) {
        if (parts.some(p => cur.matches(p))) return cur
        cur = cur.parentElement
      }
      return null
    },
    getClientRects() {
      let cur = this
      while (cur) {
        if (cur.hasAttribute('hidden') || cur.style.display === 'none') return []
        cur = cur.parentElement
      }
      return rects > 0 ? Array.from({ length: rects }, () => ({ width: 10, height: 10 })) : []
    },
    click() {
      this.clicked++
      onClick?.()
    },
  }
  return el
}

function matchesSelectorChain(el, chain) {
  const tokens = chain.trim().split(/\s+/)
  let cur = el
  let idx = tokens.length - 1
  if (tokens[idx] === '>') return false
  if (!cur.matches(tokens[idx])) return false
  idx--
  while (idx >= 0) {
    if (tokens[idx] === '>') {
      idx--
      cur = cur.parentElement
      if (!cur || !cur.matches(tokens[idx])) return false
      idx--
      continue
    }
    cur = cur.parentElement
    while (cur && !cur.matches(tokens[idx])) cur = cur.parentElement
    if (!cur) return false
    idx--
  }
  return true
}

function mount(nodes) {
  const window = new EventTarget()
  window.innerWidth = 390
  window.history = { back() {} }
  const document = {
    documentElement: createMockElement({ tag: 'html' }),
    querySelectorAll(selector) {
      const parts = selector.split(',').map(s => s.trim()).filter(Boolean)
      return nodes.filter(el => parts.some(part => matchesSelectorChain(el, part)))
    },
    querySelector(selector) {
      return this.querySelectorAll(selector)[0] ?? null
    },
    dispatchEvent() {},
  }
  let selectPanelCalls = []
  const ctx = {
    layout: {
      toggleSidebar() {},
      selectPanel(id) { selectPanelCalls.push(id) },
    },
    effect() {},
    inject() {},
  }
  window.__ModuleLoader__ = {
    load({ factory }) {
      factory(() => { throw new Error('unexpected external import') }).apply(ctx)
    },
  }
  runInNewContext(bundle, {
    window,
    document,
    getComputedStyle: el => el.style,
    Event,
    KeyboardEvent: undefined,
    queueMicrotask,
    setTimeout,
  })
  return {
    trigger: () => window.triggerMobileBack(),
    selectPanelCalls,
  }
}

test('0.4.0 narrow list view with hidden detailPane exits plugin panel instead of clicking hidden back button', () => {
  const mainPanel = createMockElement({ attrs: { 'data-global-panel': 'true' } })
  const pluginPanel = createMockElement({ tag: 'section', attrs: { 'data-plugin-panel': '' }, parent: mainPanel })
  const workspace = createMockElement({ attrs: { 'data-compact': '' }, parent: pluginPanel })
  const detailPane = createMockElement({ attrs: { class: 'xh_dMW_detailPane', hidden: '' }, parent: workspace })
  const mobileBar = createMockElement({ attrs: { class: 'xh_dMW_mobileBar' }, parent: detailPane })
  const hiddenBack = createMockElement({ tag: 'button', attrs: { class: 'xh_dMW_back' }, parent: mobileBar })
  const rowDetail = createMockElement({ attrs: { 'data-plugin-row-detail': 'pkg:row' }, parent: detailPane })
  const hiddenCrumb = createMockElement({ tag: 'button', attrs: { class: 'X_2TxG_crumb' }, parent: rowDetail })

  const app = mount([mainPanel, pluginPanel, workspace, detailPane, mobileBar, hiddenBack, rowDetail, hiddenCrumb])
  assert.equal(app.trigger(), true)
  assert.equal(hiddenBack.clicked, 0)
  assert.equal(hiddenCrumb.clicked, 0)
  assert.deepEqual(app.selectPanelCalls, [null])
})

test('0.4.0 narrow package detail clicks mobileBar back button to return to list', () => {
  const mainPanel = createMockElement({ attrs: { 'data-global-panel': 'true' } })
  const pluginPanel = createMockElement({ tag: 'section', attrs: { 'data-plugin-panel': '' }, parent: mainPanel })
  const workspace = createMockElement({ attrs: { 'data-compact': '' }, parent: pluginPanel })
  const detailPane = createMockElement({ attrs: { class: 'xh_dMW_detailPane' }, parent: workspace })
  const mobileBar = createMockElement({ attrs: { class: 'xh_dMW_mobileBar' }, parent: detailPane })
  const backBtn = createMockElement({ tag: 'button', attrs: { class: 'xh_dMW_back' }, parent: mobileBar })
  const pkgDetail = createMockElement({ attrs: { 'data-plugin-detail': 'demo' }, parent: detailPane })

  const app = mount([mainPanel, pluginPanel, workspace, detailPane, mobileBar, backBtn, pkgDetail])
  assert.equal(app.trigger(), true)
  assert.equal(backBtn.clicked, 1)
  assert.deepEqual(app.selectPanelCalls, [])
})

test('0.4.0 narrow RowDetail clicks row crumb before mobileBar back button', () => {
  const mainPanel = createMockElement({ attrs: { 'data-global-panel': 'true' } })
  const pluginPanel = createMockElement({ tag: 'section', attrs: { 'data-plugin-panel': '' }, parent: mainPanel })
  const workspace = createMockElement({ attrs: { 'data-compact': '' }, parent: pluginPanel })
  const detailPane = createMockElement({ attrs: { class: 'xh_dMW_detailPane' }, parent: workspace })
  const mobileBar = createMockElement({ attrs: { class: 'xh_dMW_mobileBar' }, parent: detailPane })
  const mobileBack = createMockElement({ tag: 'button', attrs: { class: 'xh_dMW_back' }, parent: mobileBar })
  const rowDetail = createMockElement({ attrs: { 'data-plugin-row-detail': 'demo:row' }, parent: detailPane })
  const detailTop = createMockElement({ attrs: { class: 'X_2TxG_detailTop' }, parent: rowDetail })
  const rowCrumb = createMockElement({ tag: 'button', attrs: { class: 'X_2TxG_crumb' }, parent: detailTop })

  const app = mount([mainPanel, pluginPanel, workspace, detailPane, mobileBar, mobileBack, rowDetail, detailTop, rowCrumb])
  assert.equal(app.trigger(), true)
  assert.equal(rowCrumb.clicked, 1)
  assert.equal(mobileBack.clicked, 0)
})

test('0.4.0 package detail opened from Discover clicks detailBackBar crumb before mobileBar', () => {
  const mainPanel = createMockElement({ attrs: { 'data-global-panel': 'true' } })
  const pluginPanel = createMockElement({ tag: 'section', attrs: { 'data-plugin-panel': '' }, parent: mainPanel })
  const workspace = createMockElement({ attrs: { 'data-compact': '' }, parent: pluginPanel })
  const detailPane = createMockElement({ attrs: { class: 'xh_dMW_detailPane' }, parent: workspace })
  const mobileBar = createMockElement({ attrs: { class: 'xh_dMW_mobileBar' }, parent: detailPane })
  const mobileBack = createMockElement({ tag: 'button', attrs: { class: 'xh_dMW_back' }, parent: mobileBar })
  const pkgDetail = createMockElement({ attrs: { 'data-plugin-detail': 'demo' }, parent: detailPane })
  const backBar = createMockElement({ attrs: { class: 'xh_dMW_detailBackBar' }, parent: pkgDetail })
  const returnCrumb = createMockElement({ tag: 'button', attrs: { class: 'X_2TxG_crumb' }, parent: backBar })

  const app = mount([mainPanel, pluginPanel, workspace, detailPane, mobileBar, mobileBack, pkgDetail, backBar, returnCrumb])
  assert.equal(app.trigger(), true)
  assert.equal(returnCrumb.clicked, 1)
  assert.equal(mobileBack.clicked, 0)
})

test('0.4.0 Discover entry detail clicks market crumb', () => {
  const mainPanel = createMockElement({ attrs: { 'data-global-panel': 'true' } })
  const pluginPanel = createMockElement({ tag: 'section', attrs: { 'data-plugin-panel': '' }, parent: mainPanel })
  const marketDetail = createMockElement({ attrs: { 'data-market-detail': 'pkg' }, parent: pluginPanel })
  const crumb = createMockElement({ tag: 'button', attrs: { class: 'dq5LxG_crumb' }, parent: marketDetail })

  const app = mount([mainPanel, pluginPanel, marketDetail, crumb])
  assert.equal(app.trigger(), true)
  assert.equal(crumb.clicked, 1)
})

test('legacy DSH moreBack button still takes precedence over exiting panel', () => {
  const pluginPanel = createMockElement({ tag: 'section', attrs: { 'data-plugin-panel': '' } })
  const moreBack = createMockElement({ tag: 'button', attrs: { class: 'abc_moreBack' }, parent: pluginPanel })

  const app = mount([pluginPanel, moreBack])
  assert.equal(app.trigger(), true)
  assert.equal(moreBack.clicked, 1)
  assert.deepEqual(app.selectPanelCalls, [])
})

test('hidden plugin panel and ordinary conversation return none', () => {
  const hiddenPanel = createMockElement({ tag: 'section', attrs: { 'data-plugin-panel': '', hidden: '' } })
  const hiddenBack = createMockElement({ tag: 'button', attrs: { class: 'xh_dMW_back' }, parent: hiddenPanel })
  assert.equal(mount([hiddenPanel, hiddenBack]).trigger(), 'none')
  assert.equal(hiddenBack.clicked, 0)
  assert.equal(mount([]).trigger(), 'none')
})
