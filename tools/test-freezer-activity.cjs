'use strict'

const { test } = require('node:test')
const assert = require('node:assert/strict')
const { watchActivity } = require('../rootfs-overlay/root/.dsh/freezer-activity.cjs')

// Only in-memory registries and fake PIDs. No process inspection, signals or bridge.
function agent(id) {
  return {
    id, status: 'idle', inbox: { nextTurn: [], nextStep: [] }, session: { id },
    ctx: { get(key) { if (key === 'workingDirectory') return { host() {} } } },
    async whenIdle() {},
  }
}

function fixture(t) {
  const root = agent('root')
  const live = [root]
  const events = new Map()
  const watchers = new Map()
  const jobs = []
  const remote = []
  const owned = []
  const web = []
  const owner = { terminals: new Map(), pending: new Set(), allocations: new Set(), closedIds: new Set() }
  const calls = { invalidations: 0, jobs: [], unsubscribed: false }
  let jobEvent
  const ctx = {
    on(name, callback, options) {
      assert.equal(options.global, true)
      events.set(name, callback)
      return () => events.delete(name)
    },
    agents: { list: () => [...live] },
    typertGateway: { getPendingRemoteEvents: () => remote },
    jobs: {
      list(id) {
        calls.jobs.push(id)
        return jobs.filter(job => !job.owner || job.owner === id)
      },
      events: { subscribe(filter, listener) {
        assert.deepEqual(filter, { owners: 'all' })
        jobEvent = listener
        return () => { calls.unsubscribed = true }
      } },
    },
    terminals: { list: () => owned, hasOwnerActivity: () => !!owned.length },
    terminalController: {
      owners: new Map([[root.id, owner]]),
      list: id => id === root.id ? web : [],
      async inspectActivity(a, id) {
        assert.equal(a, root)
        return owner.terminals.get(id).activity
      },
      async *watch(id, signal) {
        watchers.set(id, signal)
        yield this.list(id)
        if (!signal.aborted) await new Promise(resolve => signal.addEventListener('abort', resolve))
      },
    },
  }
  const lookup = root.ctx.get
  root.ctx.get = key => key === 'terminals' ? ctx.terminals : lookup(key)
  const watcher = watchActivity(ctx, () => { calls.invalidations++ })
  t.after(watcher.dispose)
  function tty() {
    const info = { id: 'panel-id', state: 'running' }
    const terminal = { info, pid: 321, revision: 1, activity: 'idle' }
    web.push(info)
    owner.terminals.set(info.id, terminal)
    return terminal
  }
  return { root, ctx, live, events, watchers, jobs, remote, owned, owner, web, calls, jobEvent, tty,
    emit: (name, ...args) => events.get(name)(...args), ...watcher }
}

test('Web Host loads without a global terminal tool and still checks panel activity', async t => {
  const f = fixture(t)
  delete f.ctx.terminals
  let activated = false
  require('../rootfs-overlay/root/.dsh/dsha-freezer.cjs').apply({ inject(keys, apply) {
    const host = ['agents', 'jobs', 'schedule', 'typertGateway', 'terminalController']
    if (keys.every(key => host.includes(key))) apply({ effect: () => { activated = true } })
  } })
  assert.equal(activated, true)
  assert.equal((await f.inspect(true)).reason, 'ok')
  f.tty().activity = 'busy'
  assert.equal((await f.inspect(true)).reason, 'terminal')
})

test('global creation never joins a driver; silent thinking, enqueued work, and disposal', async t => {
  const f = fixture(t)
  const child = agent('child')
  let probes = 0
  child.whenIdle = async () => { probes++ }
  f.live.push(child)
  assert.equal(f.emit('agent/created', { agent: child }), undefined)
  assert.equal(f.calls.invalidations, 1)
  child.status = 'running'
  f.emit('agent/status', { agent: child, status: 'running' })
  assert.equal((await f.inspect(true)).reason, 'agent')
  child.status = 'idle'
  child.inbox.nextTurn.push({ get content() { throw new Error('read prompt') } })
  assert.equal((await f.inspect(false)).reason, 'agent')
  child.inbox.nextTurn.pop()
  child.inbox.nextStep.push({})
  assert.equal((await f.inspect(false)).reason, 'agent')
  child.inbox.nextStep.pop()
  assert.equal((await f.inspect(false)).active, 0)
  assert.equal(probes, 0)
  assert.equal((await f.inspect(true)).active, 0)
  assert.equal(probes, 1)
  f.emit('agent/paused', { agent: child, id: 'a' })
  f.live.pop()
  f.emit('agent/disposed', { agent: child })
  assert.equal(f.watchers.get(child.id).aborted, true)
  assert.equal((await f.inspect(true)).active, 0)
  f.dispose()
  assert.equal(f.watchers.get(f.root.id).aborted, true)
  assert.equal(f.events.size, 0)
  assert.equal(f.calls.unsubscribed, true)
  assert.equal((await f.inspect(true)).reason, 'disposed')
})

test('idle next-step notices do not mask real deliveries or unknown inputs', async t => {
  const f = fixture(t)
  const notice = kind => ({ source: { kind }, get content() { throw new Error('read prompt') } })
  f.root.inbox.nextStep.push(notice('schedule'), notice('working-directory'))
  assert.equal((await f.inspect(true)).reason, 'ok')
  f.root.inbox.nextTurn.push(notice('schedule'))
  assert.equal((await f.inspect(true)).reason, 'agent')
  f.root.inbox.nextTurn.pop()
  f.root.status = 'running'
  assert.equal((await f.inspect(true)).reason, 'agent')
  f.root.status = 'idle'
  f.root.inbox.nextStep.push(notice('user'))
  assert.equal((await f.inspect(true)).reason, 'agent')
  f.root.inbox.nextStep.pop()
  f.root.inbox.nextStep.push(notice('unknown-source'))
  assert.equal((await f.inspect(true)).reason, 'agent')
})

test('idle compaction revokes a permit synchronously and invalidates a racing probe', async t => {
  const f = fixture(t)
  const append = type => f.emit('session/event', f.root.session, { type, get data() { throw new Error('read event body') } })
  assert.equal((await f.inspect(true)).reason, 'ok')
  append('assistant/message')
  assert.equal(f.calls.invalidations, 0)
  append('compaction/start')
  assert.equal(f.calls.invalidations, 1)
  append('compaction/end')
  assert.equal(f.calls.invalidations, 2)
  f.root.whenIdle = async () => { append('compaction/start'); append('compaction/end') }
  assert.notEqual((await f.inspect(true)).active, 0)
  assert.equal(f.calls.invalidations, 4)
})

test('overlapping pauses and remote requests cannot clear each other', async t => {
  const f = fixture(t)
  for (const id of ['a', 'b']) f.emit('agent/paused', { agent: f.root, id })
  f.emit('agent/resumed', { agent: f.root, id: 'a', cancelled: true })
  assert.equal((await f.inspect(true)).reason, 'interaction')
  f.remote.push({ event: 'approval/request' })
  f.emit('agent/resumed', { agent: f.root, id: 'b' })
  assert.equal((await f.inspect(true)).reason, 'interaction')
  f.remote.pop()
  assert.equal((await f.inspect(true)).active, 0)
})

test('external children and existing activation slots are protected', async t => {
  const f = fixture(t)
  f.emit('subagent/start', { runId: 'remote' })
  assert.equal((await f.inspect(true)).reason, 'agent')
  f.emit('subagent/end', { runId: 'remote' })
  f.root.ctx.get = key => key === 'subagents' ? { capacityOf: () => ({ running: 1 }) } : undefined
  assert.equal((await f.inspect(false)).reason, 'agent')
})

test('foreground and stopping jobs, ownerless deduplication; no output polling', async t => {
  const f = fixture(t)
  const child = agent('child')
  f.live.push(child)
  f.emit('agent/created', { agent: child })
  f.jobs.push({ id: 'one', status: 'running', attached: true, owner: child.id },
    { id: 'two', status: 'stopping' }, { id: 'three', status: 'completed' })
  assert.deepEqual(await f.inspect(false), { active: 2, reason: 'job', ttys: [] })
  assert.deepEqual(f.calls.jobs, [undefined, f.root.id, child.id])
  for (const type of ['output', 'progress']) f.jobEvent({ type })
  assert.equal(f.calls.invalidations, 1)
  for (const type of ['registered', 'detached', 'stopping', 'settled', 'removed']) f.jobEvent({ type })
  assert.equal(f.calls.invalidations, 6)
  while (f.live.length) f.emit('agent/disposed', { agent: f.live.pop() })
  assert.deepEqual(await f.inspect(true), { active: 1, reason: 'job', ttys: [] })
})

test('idle panel PID only with exact local identity; unknown, busy and non-panel fail closed', async t => {
  const f = fixture(t)
  const terminal = f.tty()
  f.owned.push({ sessionId: 'other-id', pid: 321, status: { kind: 'running' } })
  assert.deepEqual(await f.inspect(true), { active: 0, reason: 'ok', ttys: [321] })
  for (const state of ['unknown', 'busy']) {
    terminal.activity = state
    assert.equal((await f.inspect(true)).reason, 'terminal')
  }
  terminal.activity = 'idle'
  terminal.revision++
  assert.notEqual((await f.inspect(true)).active, 0)
  assert.equal(f.calls.invalidations, 1)
  assert.equal((await f.inspect(true)).active, 0)
  f.owner.pending.add('opening')
  assert.equal((await f.inspect(true)).reason, 'terminal')
  f.owner.pending.clear()
  f.owned[0].pid = 322
  assert.equal((await f.inspect(true)).reason, 'terminal')
  f.owned.length = 0
  const lookup = f.root.ctx.get
  f.root.ctx.get = key => key === 'workingDirectory' ? { host: () => ({ id: 'remote' }) } : lookup(key)
  assert.deepEqual((await f.inspect(true)).ttys, [])
  f.ctx.terminals.hasOwnerActivity = () => true
  assert.equal((await f.inspect(false)).reason, 'terminal')
})

test('only complete live owner information can exempt an idle shell PID', async t => {
  const f = fixture(t)
  const terminal = f.tty()
  const panel = f.ctx.terminalController
  const owners = panel.owners
  delete panel.owners
  assert.deepEqual(await f.inspect(true), { active: 0, reason: 'ok', ttys: [] })
  panel.owners = owners
  for (const key of ['pending', 'allocations', 'closedIds', 'terminals']) {
    const value = f.owner[key]
    delete f.owner[key]
    assert.deepEqual((await f.inspect(true)).ttys, [], key)
    f.owner[key] = value
  }
  delete terminal.revision
  assert.deepEqual((await f.inspect(true)).ttys, [])
  terminal.revision = 1
  assert.deepEqual((await f.inspect(true)).ttys, [321])
})

test('maintenance with public idle times out and cannot accumulate waiters', async t => {
  const f = fixture(t)
  let probes = 0
  f.root.whenIdle = () => { probes++; return new Promise(() => {}) }
  assert.equal((await f.inspect(false)).active, 0)
  assert.equal((await f.inspect(true)).reason, 'maintenance')
  assert.equal((await f.inspect(true)).reason, 'maintenance')
  assert.equal(probes, 1)
})

test('late mutation, job without event, malformed service and shutdown all veto', async t => {
  const f = fixture(t)
  f.root.whenIdle = async () => { f.emit('agent/inbox/inserted', { agent: f.root }) }
  assert.notEqual((await f.inspect(true)).active, 0)
  f.root.whenIdle = async () => { f.jobs.push({ id: 'late', status: 'running' }) }
  assert.equal((await f.inspect(true)).reason, 'job')
  f.jobs.length = 0
  f.ctx.jobs.list = () => undefined
  assert.equal((await f.inspect(true)).reason, 'unknown')
  f.ctx.jobs.list = () => []
  f.root.whenIdle = async () => f.dispose()
  assert.equal((await f.inspect(true)).reason, 'disposed')
})

test('only the first change to an idle terminal wakes the observer', async t => {
  const f = fixture(t)
  const terminal = f.tty()
  let notify
  let subscriptions = 0
  terminal.changed = () => new Promise(resolve => { subscriptions++; notify = resolve })
  await f.inspect(false)
  await f.inspect(true)
  assert.equal(subscriptions, 1)
  terminal.activity = 'busy'
  notify()
  await Promise.resolve()
  assert.equal(f.calls.invalidations, 1)
  assert.equal((await f.inspect(false)).reason, 'terminal')
  assert.equal(subscriptions, 1)
})

test('unannounced creation or disposal resets the interval then recovers', async t => {
  const f = fixture(t)
  const child = agent('unannounced')
  f.live.push(child)
  assert.notEqual((await f.inspect(true)).active, 0)
  assert.equal((await f.inspect(true)).active, 0)
  f.live.pop()
  assert.notEqual((await f.inspect(true)).active, 0)
  assert.equal((await f.inspect(true)).active, 0)
  assert.equal(f.calls.invalidations, 2)
  assert.equal(f.watchers.get(child.id).aborted, true)
})

test('maintenance ending during the probe resets the idle interval', async t => {
  const f = fixture(t)
  f.root.whenIdle = () => new Promise(resolve => setImmediate(resolve))
  assert.equal((await f.inspect(true)).reason, 'maintenance')
  assert.equal(f.calls.invalidations, 1)
})
