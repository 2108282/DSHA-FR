'use strict'

const fs = require('node:fs')
const { atomic, summarize, Plans } = require('./freezer-bridge.cjs')
const { watchActivity } = require('./freezer-activity.cjs')

const SECOND = 1000
const CALIBRATE = 300 * SECOND
const seconds = ms => Math.floor(ms / SECOND)
const pid = process.pid
const stat = fs.readFileSync('/proc/self/stat', 'utf8')
const ticks = stat.slice(stat.lastIndexOf(') ') + 2).split(' ')[19]
const instance = `1 ${pid} ${ticks}`

function knownRuntime() {
  // The module launcher fixes the DSH installation path, not the user's profile.
  try {
    const pkg = require('/usr/local/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-schedule/package.json')
    return pkg.name === '@deepseek-ai/dsh-schedule' && pkg.version === '0.4.0-rc.1'
  } catch { return false }
}

async function bounded(work, ms) {
  let timer
  try {
    return await Promise.race([work, new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error('timeout')), ms)
    })])
  } finally { clearTimeout(timer) }
}

// A SIGCONT does not advance libuv's CLOCK_MONOTONIC through Android suspend.
// This version's *internal* time input only recomputes the official scheduler's
// timer/scan in its serialized transaction. Never run, edit or recreate a task.
function canRearm(schedule, known) {
  return known && typeof schedule.runtime?.requestDrive === 'function'
}

function monitor(ctx, { dir, known, observe = watchActivity, send, now = Date.now }) {
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
  const plans = new Plans(dir, send, now)
  const sec = () => seconds(now())
  let last = sec(), rev = 0, generation = 0, policy = 0, signature = ''
  let due = 0, version = 0, closed = false, busy = false, needsCheck = false, verify = false
  let watchFailed = false
  let request, debounce, retry, previousNonce, activity
  let drift = now() - performance.now()

  function publish(reason, count = 0, ttys = [], nonce = '-', ack = 0) {
    if (closed) return
    if (watchFailed && reason !== 'disposed') reason = 'unknown'
    const ready = Number(!['starting', 'disposed', 'unknown', 'clock'].includes(reason))
    const fields = [ready, count, last, due, version, ack, reason, ttys.join(',') || '-']
    const key = fields.join(' ')
    if (signature !== key) { signature = key; rev++ }
    fields.splice(-1, 0, nonce)
    const line = `${instance} ${rev} ${sec()} ${fields.join(' ')}`
    try {
      atomic(`${dir}/state`, line)
      if (nonce !== '-') atomic(`${dir}/reply`, line)
    } catch {
      // A stale permit must not survive a failed invalidation on a full filesystem.
      try { fs.unlinkSync(`${dir}/state`) } catch {}
    }
  }

  function queue(checkBridge = false, delay = 0) {
    if (closed) return
    needsCheck = true
    verify ||= checkBridge
    if (busy || (debounce && delay)) return
    clearTimeout(debounce)
    debounce = setTimeout(drain, delay).unref()
  }

  function invalidate(schedule = false) {
    if (closed) return
    generation++
    if (schedule) {
      policy++
      due = version = 0
    } else last = sec()
    // Synchronous revocation; never await the agent from its own event callback.
    publish(schedule ? 'starting' : 'agent', 1)
    queue(schedule, schedule ? 0 : 80)
  }

  function scheduleRetry() {
    clearTimeout(retry)
    if (!closed && plans.retryAt) retry = setTimeout(() => queue(true),
      Math.max(1, Math.min(CALIBRATE, plans.retryAt - plans.elapsed()))).unref()
  }

  async function sample(req, checkBridge) {
    const epoch = generation, catalogEpoch = policy
    // In rc.1 catalog() reads committed rows and does not join the write FIFO.
    // Never await that FIFO here: its operation may itself need an idle agent.
    const schedule = ctx.schedule
    const chain = req && known ? schedule.chain : undefined
    const catalog = async () => summarize(await bounded(ctx.schedule.catalog(), 700))
    const tasks = await catalog()
    if (closed || policy !== catalogEpoch) return
    const clock = now() - performance.now()
    if (Math.abs(clock - drift) > 2000) {
      if (tasks.due && canRearm(ctx.schedule, known)) ctx.schedule.runtime.requestDrive()
      drift = clock
      // Suspend does not count as activity. Only clamp a wall clock rollback.
      last = Math.min(last, sec())
    }
    const observeNow = async () => {
      try { return await bounded(activity.inspect(Boolean(req)), 1150) }
      catch { return { active: 1, reason: 'unknown', ttys: [] } }
    }
    await plans.sync(tasks, checkBridge, plan => {
      due = seconds(plan.due_ms)
      version = plan.version
      publish('starting')
    })
    if (closed) return
    scheduleRetry()
    if (epoch !== generation) return
    if (req) {
      // Cover a mutation in flight whose post-commit event hasn't fired yet.
      const again = await catalog()
      if (again.key !== tasks.key || again.running !== tasks.running) return invalidate(true)
    }
    // Maintenance can start without changing public agent.status. Do not allow an
    // earlier whenIdle() result to sit in the bridge or catalog wait window.
    if (closed || epoch !== generation) return
    const work = await observeNow()
    if (closed || epoch !== generation) return
    due = seconds(tasks.due)
    version = plans.plan.version
    const active = work.active + tasks.running
    if (active && work.reason !== 'unknown') last = sec()
    let reason = work.reason
    if (reason === 'ok') {
      if (tasks.running || (req && known && (schedule.operation || schedule.chain !== chain))) reason = 'schedule'
      else if (due && due <= sec()) reason = 'overdue'
      else if (due && due <= sec() + 900) reason = 'near'
      else if (due && !canRearm(ctx.schedule, known)) reason = 'clock'
      else if ((due || plans.plan.cancelPending) && plans.ack !== version) reason = plans.reason
    }
    publish(reason, active, work.ttys, req?.nonce, plans.ack)
  }

  async function drain() {
    debounce = undefined
    if (closed || busy) return
    busy = true
    const req = request, check = verify
    request = undefined
    needsCheck = verify = false
    try { await sample(req, check) }
    catch {
      publish('unknown')
      if (!closed) {
        clearTimeout(retry)
        retry = setTimeout(() => queue(true), 30_000).unref()
      }
    } finally {
      busy = false
      if (needsCheck) queue()
    }
  }

  function incoming(event, file) {
    if (closed || (file !== 'request' && file !== 'resume')) return
    try {
      const path = `${dir}/${file}`
      if (fs.statSync(path).size > 200) return
      const line = fs.readFileSync(path, 'utf8').trim()
      if (file === 'resume') {
        if (line !== instance) return
        // Also used for a stale-cache refresh on screen-off. The script separately
        // records actual thaws; a refresh alone must not restart the 5-minute wait.
        generation++
        last = Math.min(last, sec())
        publish('starting')
        if (canRearm(ctx.schedule, known)) {
          ctx.schedule.runtime.requestDrive()
          drift = now() - performance.now()
        }
        queue(true)
      } else {
        const [v, p, start, revision, nonce, extra] = line.split(' ')
        if (`${v} ${p} ${start}` !== instance || revision !== String(rev) || extra !== undefined ||
            !nonce || !/^[A-Za-z0-9_-]{1,80}$/.test(nonce) || nonce === '-' || nonce === previousNonce) return
        previousNonce = nonce
        request = { nonce }
        queue(true)
      }
    } catch { publish('unknown') }
  }

  publish('starting')
  const watcher = fs.watch(dir, { persistent: false }, incoming)
  watcher.on('error', () => { watchFailed = true; publish('unknown') })
  let off
  try {
    activity = observe(ctx, () => invalidate(), known)
    off = ctx.on('schedule/changed', () => invalidate(true), { global: true })
  } catch (err) {
    watcher.close()
    activity?.dispose()
    throw err
  }
  const calibration = setInterval(() => queue(true), CALIBRATE).unref()
  queue(true)
  return () => {
    if (closed) return
    publish('disposed')
    closed = true
    clearTimeout(debounce)
    clearTimeout(retry)
    clearInterval(calibration)
    watcher.close()
    off()
    activity.dispose()
  }
}

exports.name = 'dsha-freezer'
exports.apply = function apply(ctx) {
  ctx.inject(['agents', 'jobs', 'schedule', 'typertGateway', 'terminalController'], child => {
    child.effect(() => monitor(child, { dir: '/root/.dsh/freezer-v1', known: knownRuntime() }))
  })
}
exports.monitor = monitor
