'use strict'

// Only sandbox directories, an in-memory catalog and a fake APK. No real bridge,
// credentials, signals, or handset power operations are involved.
const fs = require('node:fs')
const os = require('node:os')
const { join } = require('node:path')
const { test } = require('node:test')
const assert = require('node:assert/strict')
const { atomic, summarize, Plans } = require('../rootfs-overlay/root/.dsh/freezer-bridge.cjs')
const { monitor } = require('../rootfs-overlay/root/.dsh/dsha-freezer.cjs')
const start = Date.parse('2027-01-01T00:00:00Z')
const task = (minutes, id = 'one', status = 'active') => ({
  id, status, scheduledAt: new Date(start + minutes * 60_000).toISOString(), target: { kind: 'new' },
  get prompt() { throw new Error('access to instructions') }
})
const ack = p => ({ ...p, current_version: p.version, v: 1, status: p.due_ms ? 'armed' : 'cancelled' })
const noop = () => {}

function tmp(t) {
  const dir = fs.mkdtempSync(join(os.tmpdir(), 'dsha-host-'))
  t.after(() => {
    if (fs.realpathSync(dir) === dir && dir.startsWith(join(os.tmpdir(), 'dsha-host-'))) {
      fs.rmSync(dir, { recursive: true })
    }
  })
  return dir
}

test('only active times affect wake, all executions protect, no content accessed', () => {
  const rows = [task(30), task(10, 'two', 'paused'), task(20, 'three'), task(20, 'four')]
  const a = summarize(rows)
  assert.equal(a.due, start + 1_200_000)
  assert.deepEqual(summarize([...rows].reverse()), a)
  assert.notEqual(summarize(rows.slice(0, 3)).key, a.key)
  assert.equal(summarize([{ status: 'ended', executionActive: true }]).running, 1)
  assert.throws(() => summarize([{ status: 'active', scheduledAt: 'bad', id: 'x' }]))
  assert.throws(() => summarize([{ status: 'indeterminate' }]))
})

test('lost ACK and Host restart query the exact original id, cancellation supersedes it', async t => {
  const dir = tmp(t), sent = []
  const send = async (action, p) => {
    sent.push([action, p.request_id])
    if (sent.length === 1) throw new Error('timeout')
    return ack(p)
  }
  const next = summarize([task(45)])
  const a = new Plans(dir, send, () => start)
  await a.sync(next, true, noop)
  assert.equal(a.ack, start)
  const b = new Plans(dir, send, () => start - 1000)
  await b.sync(next, true, noop)
  assert.equal(b.ack, start)
  assert.deepEqual(sent, ['plan', 'status', 'status'].map(action => [action, a.plan.request_id]))
  await b.sync(summarize([]), true, noop)
  assert.equal(b.ack, start + 1)
  assert.notEqual(a.plan.request_id, b.plan.request_id)
  assert.equal(b.plan.due_ms, 0)
})

test('wrong id, old version, changed time, unknown protocol and bridge loss never authorize', async t => {
  for (const change of [{ request_id: 'wrong' }, { version: 1 }, { current_version: 1 },
    { due_ms: 42 }, { v: 2 }, { status: 'cancelled' }, null]) {
    const plan = new Plans(tmp(t), async (_, p) => change && { ...ack(p), ...change }, () => start, () => start)
    await plan.sync(summarize([task(30)]), true, noop)
    assert.equal(plan.ack, 0)
    assert.equal(plan.retryAt, start + 30_000)
  }
})

test('transport ambiguity only reads; explicit failures retry at 30s/120s/300s with a new version', async t => {
  let time = start
  const sent = []
  const plan = new Plans(tmp(t), async (action, p) => {
    sent.push(action)
    if (sent.length <= 2) return null
    return { ...ack(p), status: 'permission', current_version: start + 900_000 }
  }, () => time, () => time)
  const next = summarize([task(90)])
  for (const wait of [30, 120, 300, 300]) {
    await plan.sync(next, true, noop)
    assert.equal(plan.retryAt, time + wait * 1000)
    assert.equal(plan.ack, 0)
    const count = sent.length
    time = plan.retryAt - 1
    await plan.sync(next, true, noop)
    assert.equal(sent.length, count)
    time++
  }
  assert.equal(plan.reason, 'permission')
  assert.ok(plan.plan.version > start + 900_000)
  assert.deepEqual(sent, ['plan', 'status', 'status', 'plan', 'plan'])
})

test('cancellation survives a restart and clock rollback without reissuing an ambiguous request', async t => {
  const dir = tmp(t), calls = []
  let online = true, wall = start, mono = 0
  const load = () => new Plans(dir, async (action, plan) => {
    calls.push([action, plan.request_id])
    return online ? ack(plan) : null
  }, () => wall, () => mono)
  const a = load(), empty = summarize([])
  await a.sync(summarize([task(30)]), true, noop)
  online = false
  await a.sync(empty, true, noop)
  assert.equal(a.plan.cancelPending, true)
  const b = load()
  assert.equal(b.plan.cancelPending, true)
  await b.sync(empty, true, noop)
  assert.equal(b.ack, 0)
  wall -= 86400_000
  online = true
  mono = 29999
  await b.sync(empty, true, noop)
  assert.equal(b.ack, 0)
  mono++
  await b.sync(empty, true, noop)
  assert.equal(b.ack, a.plan.version)
  assert.equal(load().plan.cancelPending, false)
  assert.deepEqual(calls.slice(1), ['plan', 'status', 'status', 'status'].map(k => [k, a.plan.request_id]))
})

function host(t, initial, opts = {}) {
  const dir = tmp(t)
  const f = { rows: initial, calls: [], rearmed: 0, dir, time: start }
  const ctx = {
    schedule: {
      chain: Promise.resolve(),
      catalog: async () => f.rows,
      runtime: { requestDrive() { f.rearmed++ } }
    },
    on(name, cb, options) {
      assert.equal(name, 'schedule/changed')
      assert.equal(options.global, true)
      f.change = cb
      return noop
    }
  }
  f.schedule = ctx.schedule
  f.dispose = monitor(ctx, {
    dir, now: () => f.time,
    observe(_ctx, invalidate) {
      f.invalidate = invalidate
      return { dispose: noop, async inspect(final) {
        if (final) await f.check?.()
        return f.work || { active: 0, reason: 'ok', ttys: [44, 55] }
      } }
    },
    async send(action, p) {
      f.calls.push([action, p])
      if (action === 'status') await f.duringStatus?.()
      return opts.offline ? null : ack(p)
    }
  })
  t.after(() => f.dispose())
  f.state = () => fs.readFileSync(`${dir}/state`, 'utf8').trim().split(' ')
  f.wait = async fn => {
    const until = Date.now() + 3000
    while (!fn(f.state())) {
      if (Date.now() >= until) assert.fail(`timeout: ${f.state().join(' ')}`)
      await new Promise(resolve => setTimeout(resolve, 10))
    }
    return f.state()
  }
  f.reason = reason => f.wait(s => s[11] === reason)
  f.request = nonce => atomic(`${dir}/request`, [...f.state().slice(0, 4), nonce].join(' '))
  return f
}

test('real fs.watch roundtrip binds nonce, instance, revision and verifies the bridge again', async t => {
  const f = host(t, [task(30)])
  const initial = await f.reason('ok')
  assert.equal(initial.length, 14)
  assert.equal(initial[1], String(process.pid))
  assert.equal(initial[8], String((start + 1_800_000) / 1000))
  assert.equal(initial[9], initial[10])
  f.request('probe1')
  const reply = await f.wait(s => s[12] === 'probe1')
  assert.equal(reply[13], '44,55')
  assert.equal(reply[3], initial[3])
  assert.equal(fs.readFileSync(`${f.dir}/reply`, 'utf8'), reply.join(' ') + '\n')
  assert.deepEqual(f.calls.map(c => c[0]), ['plan', 'status'])
  f.invalidate()
  assert.notEqual(f.state()[3], reply[3])
  assert.equal(f.state()[12], '-')
  await f.reason('ok')
  f.dispose()
  assert.equal(f.state()[11], 'disposed')
})

test('a new job during the last check revokes permission before returning to caller', async t => {
  const f = host(t, [])
  await f.reason('ok')
  f.check = () => {
    f.work = { active: 1, reason: 'job', ttys: [] }
    f.invalidate()
  }
  f.request('racing')
  await f.reason('job')
  assert.equal(fs.existsSync(`${f.dir}/reply`), false)
})

test('maintenance starting during the ACK wait is seen by the last idle barrier', async t => {
  const f = host(t, [task(45)])
  const initial = await f.reason('ok')
  f.duringStatus = async () => {
    await new Promise(resolve => setImmediate(resolve))
    f.work = { active: 1, reason: 'maintenance', ttys: [] }
  }
  f.request('maintenance')
  const reply = await f.wait(s => s[12] === 'maintenance')
  assert.notEqual(reply[3], initial[3])
  assert.equal(reply[11], 'maintenance')
})

test('time jumps re-arm only the official clock; near/overdue and a new-session target stay protected', async t => {
  const f = host(t, [task(60)])
  const state = await f.reason('ok')
  f.time += 45 * 60_000
  atomic(`${f.dir}/resume`, state.slice(0, 3).join(' '))
  await f.reason('near')
  assert.equal(f.rearmed, 1)
  f.time += 15 * 60_000
  f.change()
  assert.equal(f.state()[10], '0')
  await f.reason('overdue')
  f.rows = [task(60, 'one', 'ended')]
  f.work = { active: 1, reason: 'agent', ttys: [] }
  f.change()
  await f.reason('agent')
  assert.equal(f.state()[8], '0')
})

test('clock protection follows the live scheduler, including provider loss and recovery', async t => {
  const f = host(t, [task(30)])
  const runtime = f.schedule.runtime
  await f.reason('ok')
  delete f.schedule.runtime
  f.request('lost-clock')
  const denied = await f.wait(s => s[12] === 'lost-clock')
  assert.equal(denied[11], 'clock')
  assert.equal(denied[5], '0')
  f.schedule.runtime = { requestDrive: true }
  f.change()
  await f.reason('clock')
  f.schedule.runtime = runtime
  f.change()
  await f.reason('ok')
  f.time += 20 * 60_000
  f.change()
  await f.reason('near')
  assert.equal(f.rearmed, 1)
})

test('no clock hook is needed without a future task; a live hook cannot replace the APK receipt', async t => {
  await host(t, [task(30)], { offline: true }).reason('unconfirmed')
  const f = host(t, [], { offline: true })
  delete f.schedule.runtime
  await f.reason('ok')
  f.request('empty')
  assert.equal((await f.wait(s => s[12] === 'empty'))[11], 'ok')
})

test('offline cancellation of the last alarm blocks a permit, unlike an initially empty catalog', async t => {
  const opts = {}, f = host(t, [task(30)], opts)
  await f.reason('ok')
  opts.offline = true
  f.rows = []
  f.change()
  const state = await f.reason('unconfirmed')
  assert.equal(state[8], '0')
  f.request('pending-cancel')
  assert.equal((await f.wait(s => s[12] === 'pending-cancel'))[11], 'unconfirmed')
  assert.deepEqual(f.calls.map(c => c[0]), ['plan', 'plan', 'status'])
})

test('uncommitted or newly queued schedule writes veto the final idle result even with unchanged catalogs', async t => {
  for (const kind of ['operation', 'chain']) {
    const f = host(t, [])
    await f.reason('ok')
    if (kind === 'operation') f.schedule.operation = { settled: new Promise(() => {}) }
    else f.check = () => { f.schedule.chain = Promise.resolve() }
    f.request(kind)
    assert.equal((await f.wait(s => s[12] === kind))[11], 'schedule')
  }
})

test('resume after a backward clock correction cannot publish a future last activity', async t => {
  const f = host(t, [])
  const initial = await f.reason('ok')
  f.time -= 86400_000
  atomic(`${f.dir}/resume`, initial.slice(0, 3).join(' '))
  const state = await f.wait(s => s[11] === 'ok' && Number(s[4]) === f.time / 1000)
  assert.equal(Number(state[7]), f.time / 1000)
})

test('Host launcher and all coordinated Lite files match the full overlay', () => {
  const read = path => fs.readFileSync(join(__dirname, '..', path), 'utf8')
  const manifest = read('lite-update/coordinated-update.list').trim().split('\n')
  const launch = read('scripts/start.sh')
  assert.equal(launch, read('magisk-module/scripts/start.sh'))
  for (const name of ['freezer-activity.cjs', 'freezer-bridge.cjs', 'dsha-freezer.cjs', 'dsha-freezer.patch.yml']) {
    const entry = `rootfs-overlay/root/.dsh/${name}`
    assert.ok(manifest.includes(entry))
    assert.ok(launch.includes(`/root/.dsh/${name}`))
    assert.equal(read(entry), read(`lite-update/${entry}`))
  }
  assert.match(launch, /--patch \/root\/\.dsh\/dsha-freezer\.patch\.yml/)
  assert.match(read('rootfs-overlay/root/.dsh/dsha-freezer.patch.yml'), /name: \/root\/\.dsh\/dsha-freezer\.cjs/)
})

// Optional on a build runner without DSH. Load only the published runtime class,
// with a fresh synthetic domain, fake agent/inbox and no reference to a live Host.
test('published scheduler re-arms from wall time and consumes a simulated occurrence once', async t => {
  const base = process.env.DSHA_TEST_SCHEDULE_DIR || '/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-schedule'
  if (!process.env.DSHA_TEST_SCHEDULE_DIR && !fs.existsSync(`${base}/lib/types/runtime.js`)) {
    return t.skip('published DSH scheduler runtime not installed')
  }
  const { ScheduleRuntime } = await import(`${base}/lib/types/runtime.js`)
  let time = start, deliveries = 0
  t.mock.method(Date, 'now', () => time)
  let row = {
    record: { kind: 'after', afterSeconds: 3600, title: 'fixture', prompt: 'fixture', id: 'test',
      scheduledAt: new Date(start + 3600_000).toISOString() },
    status: 'active', target: { kind: 'session', sessionId: 'fixture' }, involvedSessionIds: [],
    deliveryHistory: { records: [], earlierRecordsUnavailable: false, earlierRecordsPruned: false }
  }
  const warnings = []
  const ctx = { fiber: { isDisposed: false }, agents: { withoutInitiator: fn => fn() }, sessions: { flush: async () => true },
    get: noop, waterfall: (_name, _id, next) => next(), logger: { warn: message => warnings.push(message) } }
  const runtime = new ScheduleRuntime(ctx, () => [row], fn => fn(), async item => { row = item }, noop,
    { retention: { days: 1, records: 1 } }, async () => ({ session: {}, followup() { deliveries++ },
      whenIdle: async () => {} }))
  t.after(() => runtime.dispose())
  const drive = async () => {
    runtime.requestDrive()
    await runtime.time.running
    assert.deepEqual(warnings, [])
  }
  await drive()
  assert.equal(runtime.time.timer._idleTimeout, 3600_000)
  time += 3300_000 // Android slept; libuv hasn't counted that time.
  await drive()
  assert.equal(runtime.time.timer._idleTimeout, 300_000)
  assert.equal(deliveries, 0)
  time += 300_000
  await drive()
  await drive()
  assert.equal(deliveries, 1)
  assert.equal(row.status, 'ended')
})
