'use strict'

const fs = require('node:fs')
const { randomUUID, createHash } = require('node:crypto')

function atomic(file, line, durable = false) {
  const tmp = `${file}.${process.pid}.tmp`
  fs.writeFileSync(tmp, `${line}\n`, { mode: 0o600, flush: durable })
  fs.renameSync(tmp, file)
}

// Do not retain the catalog (which also contains task instructions). Include all active
// identities, even when an edit or a same-time replacement leaves the minimum unchanged.
function summarize(rows) {
  if (!Array.isArray(rows)) throw new Error('catalog')
  let due = 0, running = 0
  const times = []
  for (const row of rows) {
    if (!['active', 'paused', 'ended'].includes(row.status)) throw new Error('status')
    if (row.executionActive) running++
    if (row.status !== 'active') continue
    const ms = Date.parse(row.scheduledAt)
    if (!Number.isSafeInteger(ms) || ms <= 0 || new Date(ms).toISOString() !== row.scheduledAt ||
        typeof row.id !== 'string' || !row.id) throw new Error('schedule')
    if (!due || ms < due) due = ms
    times.push(JSON.stringify([row.id, ms, row.updatedAt]))
  }
  return { running, due, key: createHash('sha256').update(times.sort().join('\n')).digest('hex') }
}

async function bridge(action, plan) {
  const token = fs.readFileSync('/root/.dsh/.bridge_token', 'utf8').trim()
  if (!token) throw new Error('auth')
  const url = new URL(`http://127.0.0.1:3095/app/freeze/${action}`)
  url.searchParams.set('v', '1')
  url.searchParams.set('request_id', plan.request_id)
  if (action === 'plan') {
    url.searchParams.set('version', plan.version)
    url.searchParams.set('due_ms', plan.due_ms)
  }
  const res = await fetch(url, { headers: { 'X-Token': token }, redirect: 'error', signal: AbortSignal.timeout(950) })
  if (!res.ok) throw new Error('transport')
  return res.json()
}

const positive = n => Number.isSafeInteger(n) && n > 0
const backoff = [30_000, 120_000, 300_000]

// Calls are serialized by the Host. Persist the request BEFORE attempting a write, so
// a crash immediately after registration is indistinguishable from any other lost ACK.
class Plans {
  constructor(dir, send = bridge, now = Date.now, elapsed = () => performance.now()) {
    this.file = `${dir}/plan`
    this.send = send
    this.now = now
    // Backoff is elapsed time, not a calendar deadline. Never wait until the old
    // wall clock catches up after a time correction.
    this.elapsed = elapsed
    this.high = this.ack = this.failures = this.retryAt = 0
    this.reason = 'unconfirmed'
    this.replace = false
    try {
      const old = JSON.parse(fs.readFileSync(this.file, 'utf8'))
      if (positive(old.version) && /^[a-f0-9-]{36}$/.test(old.request_id)) {
        this.high = old.version
        this.plan = old
      }
    } catch (err) {
      // If local state was lost, the receiver's monotonic high-water mark prevents replay.
      if (err.code !== 'ENOENT' && !(err instanceof SyntaxError)) throw err
    }
  }

  async sync({ key, due }, verify, publish) {
    const changed = key !== this.plan?.key || due !== this.plan?.due_ms
    const now = this.now()
    if (!changed) {
      if (this.retryAt > this.elapsed() || (!verify && !this.retryAt)) return
    }
    if (changed) this.failures = this.retryAt = 0
    const write = changed || this.replace
    if (write) {
      const version = Math.max(this.high + 1, now)
      if (!positive(version)) throw new Error('version')
      const plan = { key, due_ms: due, version, request_id: randomUUID() }
      // A previously attempted arm may have succeeded even if its ACK was lost.
      // Keep that obligation across a crash, an ambiguous cancel and a new ID.
      if (!due && (this.plan?.due_ms || this.plan?.cancelPending)) plan.cancelPending = true
      atomic(this.file, JSON.stringify(plan), true)
      this.plan = plan
      this.high = version
      this.ack = 0
      this.replace = false
      this.reason = 'unconfirmed'
      publish(plan) // immediate alarms need to see the new identity before dispatch
    }
    const p = this.plan
    let reply
    const ask = async action => {
      try {
        const r = await this.send(action, p)
        if (r?.v === 1 && r.request_id === p.request_id && Number.isSafeInteger(r.current_version) &&
            r.current_version >= 0) return r
      } catch { /* never log request URLs, headers, or response bodies */ }
    }
    if (write) reply = await ask('plan')
    if (!reply) reply = await ask('status')
    this.ack = 0
    this.reason = 'unconfirmed'
    if (reply) {
      this.high = Math.max(this.high, reply.current_version)
      const matches = reply.version === p.version && reply.current_version === p.version && reply.due_ms === due
      if (matches && reply.status === (due ? 'armed' : 'cancelled')) {
        if (p.cancelPending) {
          const cleared = { ...p, cancelPending: false }
          atomic(this.file, JSON.stringify(cleared), true)
          this.plan = cleared
        }
        this.ack = p.version
        this.failures = this.retryAt = 0
        this.reason = 'ok'
        return
      }
      if (matches && reply.status === 'fired' && due && due <= this.now() + 300_000) {
        this.retryAt = 0
        return
      }
      this.replace = ['permission', 'failed', 'stale', 'unknown', 'fired'].includes(reply.status) ||
        reply.current_version > p.version
      if (reply.status === 'permission') this.reason = 'permission'
    }
    // Ambiguous transport results only retry the read. Explicit rejection authorizes
    // a new version, never another write using the old request ID.
    this.retryAt = this.elapsed() + backoff[Math.min(this.failures++, backoff.length - 1)]
  }
}

module.exports = { atomic, summarize, Plans }
