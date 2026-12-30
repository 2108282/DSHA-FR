'use strict'

// Host-only, read-only probes. Never join an agent's driver from a Cordis listener.
const blocked = (reason, active = 1) => ({ active, reason, ttys: [] })

function list(items) {
  if (!Array.isArray(items)) throw new Error('Unrecognized activity service')
  return items
}

// WebTerminalInfo intentionally has no PID. Only use a matching local
// BrowserTerminal when its owner exposes the guards. Never infer a PID from a title,
// a command line, or the order of two independently maintained terminal lists.
function localTerminal(agent, info, owner) {
  if (owner?.pending?.size !== 0 || owner.allocations?.size !== 0) return
  const terminal = owner.terminals?.get?.(info.id)
  if (!terminal || terminal.info !== info || owner.closedIds?.has?.(info.id) !== false) return
  if (!Number.isSafeInteger(terminal.revision)) return
  const wd = agent.ctx.get('workingDirectory')
  if (typeof wd?.host !== 'function' || wd.host(agent.session) !== undefined) return
  if (Number.isSafeInteger(terminal.pid) && terminal.pid > 1) return terminal
}

exports.watchActivity = function watchActivity(ctx, invalidate) {
  const { agents, jobs, terminalController: panel, typertGateway } = ctx
  const disposers = []
  const pauses = new Map()
  const children = new Set()
  const watchers = new Map()
  const terminalRevisions = new WeakMap()
  const observing = new WeakSet()
  const inspecting = new WeakSet()
  const waiting = new WeakSet()
  let revision = 0
  let disposed = false
  let failed = false

  function changed() {
    if (disposed) return
    revision++
    // Filesystem failures in the consumer must never break a turn or creation.
    try { invalidate() } catch { failed = true }
  }

  function unwatch(agent) {
    watchers.get(agent)?.abort()
    watchers.delete(agent)
    pauses.delete(agent)
  }

  function watch(agent) {
    if (watchers.has(agent)) return
    const stop = new AbortController()
    watchers.set(agent, stop)
    // This is a roster subscription, not a terminal-output stream. The first
    // snapshot is accounted for by the initial scan or agent/created.
    void (async () => {
      let initial = true
      try {
        for await (const _ of panel.watch(agent.id, stop.signal)) {
          if (stop.signal.aborted) return
          if (!initial) changed()
          initial = false
        }
      } catch { /* An interrupted roster cannot prove quiescence. */ }
      if (!stop.signal.aborted) {
        failed = true
        changed()
      }
    })()
  }

  function dispose() {
    if (disposed) return
    disposed = true
    for (const agent of watchers.keys()) unwatch(agent)
    for (const remove of disposers.reverse()) remove()
    children.clear()
    pauses.clear()
  }

  function on(event, update) {
    disposers.push(ctx.on(event, payload => {
      if (disposed) return
      try { update?.(payload) } catch { failed = true }
      changed()
    }, { global: true }))
  }

  try {
    on('agent/created', ({ agent }) => watch(agent))
    on('agent/disposed', ({ agent }) => unwatch(agent))
    on('agent/status')
    on('agent/paused', ({ agent, id }) => {
      if (!pauses.has(agent)) pauses.set(agent, new Set())
      pauses.get(agent).add(id)
    })
    on('agent/resumed', ({ agent, id }) => {
      const pending = pauses.get(agent)
      pending?.delete(id)
      if (!pending?.size) pauses.delete(agent)
    })
    for (const kind of ['inserted', 'claimed', 'discarded']) on(`agent/inbox/${kind}`)
    // Manual compaction can start and end with public status still idle. Revoke
    // permits on both edges; whenIdle() also covers maintenance already in flight.
    disposers.push(ctx.on('session/event', (_session, event) => {
      if (event.type === 'compaction/start' || event.type === 'compaction/end') changed()
    }, { global: true }))
    on('subagent/start', ({ runId }) => children.add(runId))
    on('subagent/end', ({ runId }) => children.delete(runId))
    disposers.push(jobs.events.subscribe({ owners: 'all' }, event => {
      if (event.type !== 'output' && event.type !== 'progress') changed()
    }))
    for (const agent of list(agents.list())) watch(agent)
  } catch (error) {
    dispose()
    throw error
  }

  function pendingStep(message) {
    // Only ignore passive nextStep notices on idle agents. A real schedule
    // followup goes to nextTurn, which always blocks even with the same source.
    const kind = message?.source?.kind
    return kind !== 'schedule' && kind !== 'working-directory'
  }

  function busy(live) {
    if (disposed) return blocked('disposed')
    if (failed) return blocked('unknown')
    if (watchers.size !== live.length || live.some(agent => !watchers.has(agent))) {
      // Recover a missed edge, but never reuse the old idle interval.
      const current = new Set(live)
      for (const agent of watchers.keys()) if (!current.has(agent)) unwatch(agent)
      for (const agent of live) watch(agent)
      changed()
      return blocked('unknown')
    }
    const remote = list(typertGateway.getPendingRemoteEvents()).length
    if (pauses.size || remote) return blocked('interaction', Math.max(pauses.size, remote))
    const running = new Set()
    for (const agent of live) {
      if (!agent.id) return blocked('unknown')
      if (agent.status !== 'idle' || list(agent.inbox.nextTurn).length || list(agent.inbox.nextStep).some(pendingStep)) {
        running.add(agent)
      }
      // Starting, external and stopping children may not yet (or no longer)
      // appear in agents.list(). Also covers a monitor loaded mid-activation.
      const tree = agent.ctx.get('subagents')
      if (tree && tree.capacityOf(agent).running !== 0) running.add(agent)
    }
    if (running.size || children.size) return blocked('agent', Math.max(running.size, children.size))

    const activeJobs = new Set()
    for (const owner of [undefined, ...live.map(agent => agent.id)]) {
      // list(owner) includes ownerless and foreground-attached jobs as well.
      for (const job of list(jobs.list(owner))) {
        if (!['completed', 'failed', 'killed'].includes(job.status)) activeJobs.add(job.id)
      }
    }
    if (activeJobs.size) return blocked('job', activeJobs.size)
  }

  // Arm only after an idle observation. The first output/state edge invalidates
  // it; no stream processing or per-chunk snapshots while a command runs.
  function observeIdle(terminal, signal) {
    const previous = terminalRevisions.get(terminal)
    terminalRevisions.set(terminal, terminal.revision)
    if (previous !== undefined && previous !== terminal.revision) changed()
    if (observing.has(terminal) || typeof terminal.changed !== 'function') return
    observing.add(terminal)
    const finish = () => {
      observing.delete(terminal)
      terminalRevisions.delete(terminal)
      if (!signal.aborted) changed()
    }
    void terminal.changed(terminal.revision, signal).then(finish, finish)
  }

  async function checkTerminals(agent) {
    // The optional terminal tool has a per-preset registry, not a global Web service.
    // Web's panel must still be inspected when the tool isn't installed.
    const terminals = agent.ctx.get('terminals')
    const owned = terminals ? list(terminals.list(agent)) : []
    if (!owned.length && terminals?.hasOwnerActivity(agent)) return null // unpublished spawn
    const owner = panel.owners?.get?.(agent.id)
    if (owner?.pending?.size || owner?.allocations?.size) return null
    const web = list(panel.list(agent.id)).filter(info => info.state !== 'exited')
    const idle = new Set()
    for (const info of web) {
      if (info.state !== 'running' || inspecting.has(info)) return null
      inspecting.add(info)
      try {
        if (await panel.inspectActivity(agent, info.id) !== 'idle') return null
      } finally { inspecting.delete(info) }
      if (!watchers.has(agent)) return null
      const terminal = localTerminal(agent, info, owner)
      if (!terminal) continue // no script exemption; a surviving shell still vetoes
      observeIdle(terminal, watchers.get(agent).signal)
      idle.add(terminal.pid)
    }
    // The agent registry can also contain non-panel PTYs. Their 'running'
    // status is not idle evidence. Agent and Web terminal ids are unrelated.
    for (const tty of owned) {
      if (tty.status.kind !== 'exited' && !idle.has(tty.pid)) return null
    }
    return [...idle]
  }

  async function quiescent(agent) {
    // A stuck maintenance task has no cancellation API for its observer. Keep
    // at most one waiter per agent, even across repeated freeze requests.
    if (waiting.has(agent)) return false
    waiting.add(agent)
    // An idle driver settles in microtasks. If the probe spans a Host turn,
    // maintenance just finished: invalidate the previous idle interval as well.
    let delayed = false
    const turn = setImmediate(() => { delayed = true })
    try {
      await agent.whenIdle()
      return !delayed
    } finally {
      clearImmediate(turn)
      waiting.delete(agent)
      if (delayed && watchers.has(agent)) changed()
    }
  }

  async function inspect(final = false) {
    let timer
    let phase = 'terminal'
    const epoch = revision
    try {
      const live = list(agents.list())
      const active = busy(live)
      if (active) return active
      const timeout = new Promise(resolve => {
        timer = setTimeout(() => resolve(null), 1000)
      })
      const ttys = await Promise.race([Promise.all(live.map(checkTerminals)), timeout])
      if (!ttys || ttys.includes(null)) return blocked('terminal')
      if (final && revision === epoch && !disposed) {
        phase = 'maintenance'
        const idle = await Promise.race([Promise.all(live.map(quiescent)), timeout])
        if (!idle || idle.includes(false)) return blocked('maintenance')
      }
      // There is no await after this read. Events racing either asynchronous
      // probe revoke the earlier verdict, even if the new work already ended.
      const now = list(agents.list())
      const changedState = busy(now)
      if (changedState) return changedState
      if (epoch !== revision || now.length !== live.length || now.some((a, i) => a !== live[i])) {
        return blocked('unknown')
      }
      return { active: 0, reason: 'ok', ttys: ttys.flat().sort((a, b) => a - b) }
    } catch {
      return blocked(phase === 'maintenance' ? phase : 'unknown')
    } finally { clearTimeout(timer) }
  }

  return { inspect, dispose }
}
