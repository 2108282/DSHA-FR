/**
 * dsh-task-notifier — DSHA builtin server plugin.
 *
 * 全生命周期通知与交互控制器：
 * 1. 运行中通知：通过 /app/task/running 实时推送进度，带「🛑 停止任务」紧急制动按钮；
 * 2. 任务完成通知：监听 turn/end（结合 1.5s 停稳防抖与交互态过滤），通过 /app/notify 推送完成卡片，回复入口由 APK 提供；
 * 3. 任务紧急制动：监听 /root/.dsh/.cancel_requested，通过 ctx.inject(['agents']) 调用 agent.cancel() 真正中止工作；
 * 4. 双向闭环审批：支持手机通知栏/灵动岛与网页端双向决策，谁先点谁生效，点击后自动撤回通知与浮层。
 */
import { readFileSync, existsSync, unlinkSync, writeFileSync } from 'node:fs'
import { activity, decisionText, failureText, observe } from './events.js'

// 保持无模块级硬依赖，防止阻塞插件树初始化
export const name = 'dsh-task-notifier'
export const inject = []

const CANCEL_FLAG = '/root/.dsh/.cancel_requested'
const DECISION_FLAGS = [
  '/root/.dsh/.approval_decision',
  '/sdcard/Download/DSHA/.approval_decision',
  '/root/内部存储/.approval_decision'
]
const TOKEN_PATH = '/root/.dsh/.bridge_token'
const THROTTLE_MS = 2000

let cachedToken = ''
function bridgeToken() {
  if (cachedToken) return cachedToken
  try {
    cachedToken = readFileSync(TOKEN_PATH, 'utf-8').trim()
  } catch {
    cachedToken = ''
  }
  return cachedToken
}

const BRIDGE_PORTS = [3095, 3090]

/** 通过硬件桥发送 HTTP 请求（Native 3095 优先，3090 兜底） */
async function callBridge(endpoint, params = {}) {
  const token = bridgeToken()
  if (!token) return
  for (const port of BRIDGE_PORTS) {
    try {
      const url = new URL(`http://127.0.0.1:${port}${endpoint}`)
      url.searchParams.set('token', token)
      for (const [k, v] of Object.entries(params)) {
        if (v !== undefined && v !== null) {
          url.searchParams.set(k, String(v))
        }
      }
      const resp = await fetch(url.toString(), { signal: AbortSignal.timeout(3000) })
      await resp.text()
      if (resp.ok || resp.status !== 404) return
    } catch (error) {
      // 超时并不意味着手机未收到，不能换端口重复投递。
      if (error?.cause?.code !== 'ECONNREFUSED') return
    }
  }
}

const RESULTS = {
  aborted: ['⚠️ 任务已终止', '已按指令停止操作，点击查看或继续对话'],
  'max-tokens': ['📏 达到最大长度', '已达单次最大输出限制，可发送“继续”接着生成'],
  blocked: ['🛡️ 任务已挂起', '等待安全授权或前置条件处理'],
  interrupted: ['⚡ 连接异常中断', '与容器连接丢失，点击重新进入'],
}

function summary(text) {
  const clean = text.replace(/\s+/g, ' ').trim()
  return clean.length > 60 ? clean.slice(0, 60) + '…' : clean
}

// 通知可能在锁屏显示。只取已知操作的可读目标，不转发脚本、正文、补丁、手机输入或工具返回体。
function formatTool(data, label) {
  const name = data.name
  if (/^mcp__phone__(?:tap|tap_xy|screen|scroll|type|key|collect)$/.test(name)) return '正在执行屏幕操作'
  if (!/^(?:read|read_image|write|edit|apply_patch|grep|glob|bash|shell|skill|web_search|web_fetch)$/.test(name)) return label
  let args = data.arguments
  if (typeof args === 'string') {
    if (args.length > 262144) return label
    try { args = JSON.parse(args) } catch { return label }
  }
  if (!args || typeof args !== 'object') return label
  let detail
  switch (name) {
    case 'bash': case 'shell': {
      // 仅显示已知命令与子命令，不回显命令行参数、赋值或多段命令。
      if (typeof args.command !== 'string') return label
      const words = args.command.trim().split(/\s+/, 2)
      if (!/^(?:git|node|npm|pnpm|yarn|python3?|java|javac|gradle|ls|pwd|cat|rg|grep|diff|cmp|stat|tar|unzip|curl|sh|bash)$/.test(words[0])) return label
      detail = words[0]
      if (detail === 'git' && /^(?:status|diff|log|show|branch|add|commit|push|pull|fetch|checkout|switch|restore|merge|rebase|rev-parse|ls-files)$/.test(words[1])) detail += ' ' + words[1]
      break
    }
    case 'apply_patch': {
      // 仅识别标准补丁头中的单文件目标，多文件或格式异常时只显示动作。
      if (typeof args.input !== 'string' || args.input.length > 262144) return label
      const target = /^\*\*\* Begin Patch\r?\n\*\*\* (?:Update|Add|Delete) File: ([^\r\n]+)\r?\n/.exec(args.input)
      if (!target || /\n\*\*\* (?:Update|Add|Delete) File: /.test(args.input.slice(target[0].length - 1))) return label
      detail = target[1]
      break
    }
    case 'skill': detail = args.name; break
    case 'grep': case 'glob': detail = args.pattern; break
    case 'web_search': detail = args.query ?? (Array.isArray(args.queries) ? args.queries[0] : null); break
    case 'web_fetch': {
      try {
        const url = new URL(args.url)
        if (url.protocol === 'https:' || url.protocol === 'http:') detail = url.hostname
      } catch { return label }
      break
    }
    default: detail = args.file_path ?? args.path ?? args.filePath
  }
  if (typeof detail !== 'string' || !detail.trim() || detail.length > 512) return label
  if (!/^[\p{L}\p{N} ._/*-]+$/u.test(detail)) return label
  if (/password|passwd|secret|token|authorization|cookie|bearer|api[_.-]?key|private[ _-]?key|credential|\.env\b|\.ssh\b|id_rsa|id_ed25519|github_pat_|gh[pousr]_|\bsk-|密钥|密码|验证码|[a-z0-9_-]{32,}|\d{7,}/i.test(detail)) return label
  const chars = Array.from(detail.trim())
  return `${label}: ${chars.length > 40 ? '…' + chars.slice(-39).join('') : detail.trim()}`
}

const GOAL_GRACE_MS = 8000

function armedGoal(ctx, agents, s) {
  let agent = s.agent
  try { agent = agents?.get?.(s.id) ?? agent } catch {}
  try {
    const goals = ctx.get?.('goals')
    if (agent && goals?.get) {
      const g = goals.get(agent)
      if (!g || g.phase !== 'active' || g.activation !== 'armed') return false
      if (Number.isFinite(g.roundsStarted) && Number.isFinite(g.maxGoalRounds) && g.roundsStarted >= g.maxGoalRounds) return false
      return true
    }
  } catch {} // 旧版没有公开目标服务或无法读取实时 activation，不凭持久 phase === 'active' 永久吞通知。
  return false
}

function hasPendingWork(ctx, agents, s, checkRunning) {
  let agent = s.agent
  try { agent = agents?.get?.(s.id) ?? agent } catch {}
  function projection(name) {
    try {
      const projections = ctx.get?.('sessionProjections') ?? ctx.sessionProjections
      return projections?.stateOf(s.session, name)
    } catch { return undefined }
  }
  try {
    if (checkRunning && agent?.status === 'running') return true
    const inbox = agent?.inbox
    if (inbox?.nextTurn?.length || inbox?.nextStep?.length) return true
    if (inbox?.nextTurn && inbox?.nextStep) return false
  } catch {} // 旧核心或已释放的 Agent 退回到只读投影。
  const inbox = projection('inbox')
  const queues = inbox?.queues ?? inbox
  return Boolean(queues?.['next-turn']?.length || queues?.['next-step']?.length || inbox?.view?.admitting?.length)
}

function modelOf(ctx, agents, s) {
  let agent = s.agent
  try { agent = agents?.get?.(s.id) ?? agent } catch {}
  const pick = (src) => {
    const provider = typeof src?.provider === 'string' ? src.provider.replace(/[\r\n\t]+/g, ' ').trim().slice(0, 64) : ''
    const model = typeof src?.model === 'string' ? src.model.replace(/[\r\n\t]+/g, ' ').trim().slice(0, 128) : ''
    return (provider || model) ? { provider, model } : null
  }
  try { const cur = pick(agent?.model?.current?.()); if (cur) return cur } catch {}
  try { const proj = ctx.sessionProjections?.stateOf?.(s.session, 'modelSelection'); const used = pick(proj?.pending ?? proj?.lastUsed); if (used) return used } catch {}
  try { const opt = pick(agent?.options); if (opt) return opt } catch {}
  return { provider: '', model: '' }
}

export function apply(ctx) {
  let agents, last, trailingTimer, owner
  let disposed = false
  let order = 0
  let deliveries = Promise.resolve()

  // APK 只有一张运行卡。串行发送，提问和审批不能被别的会话或滞后的进度顶掉。
  function post(path, params, valid = () => true) {
    deliveries = deliveries.then(() => {
      if (!disposed && valid()) return callBridge(path, params)
    }).catch(() => {})
  }

  function render(immediate = false) {
    clearTimeout(trailingTimer)
    if (disposed || owner) return
    let target
    for (const s of states.values()) {
      if (s.approvals.size) return
      if (!s.view) continue
      if (!target || s.view.priority > target.view.priority ||
        (s.view.priority === target.view.priority && s.view.order > target.view.order)) target = s
    }
    if (!target) return
    const { text, kind } = target.view
    const { provider, model } = modelOf(ctx, agents, target)
    if (last?.target === target && last.kind === kind && last.text === text
      && last.provider === provider && last.model === model) return
    const wait = THROTTLE_MS - (Date.now() - (last?.time ?? 0))
    if (!immediate && kind === 'running' && last?.kind === 'running' && wait > 0) {
      trailingTimer = setTimeout(() => render(true), wait)
      trailingTimer.unref?.()
      return
    }
    const sent = last = { target, text, kind, provider, model, time: Date.now() }
    if (kind === 'running') target.lastRunning = target.view
    const params = { title: kind === 'ask' ? '💬 助手提问' : '正在执行', text }
    if (provider) params.provider = provider
    if (model) params.model = model
    post(`/app/task/${kind}`, params,
      () => !owner && last === sent && Boolean(target.view))
  }

  function show(s, kind, text, immediate = false) {
    s.view = { kind, text, priority: kind === 'ask' ? 2 : s.child ? 0 : 1, order: ++order }
    render(immediate)
  }

  function notify(s, title, text) {
    if (s.notified) return
    s.notified = true
    const { provider, model } = modelOf(ctx, agents, s)
    const params = { title, text }
    if (provider) params.provider = provider
    if (model) params.model = model
    post('/app/notify', params, () => states.get(s.id) === s &&
      (s.reason.kind !== 'completed' || (!s.stoppedFromPhone && !hasChild(s) && !hasPendingWork(ctx, agents, s, true))))
    // /app/notify 会清空 APK 唯一的运行卡，仍有其他会话时恢复它。
    last = undefined
    render(true)
  }

  function hasChild(s) {
    for (const child of states.values()) {
      if (child.ended || !child.parent) continue
      let parent = child.parent
      for (let depth = 0; parent && depth < states.size; depth++) {
        if (parent === s.id) return true
        parent = states.get(parent)?.parent
      }
    }
    return false
  }

  function completeWhenIdle(s) {
    if (!s.ended || s.child || s.reason.kind !== 'completed' || s.stoppedFromPhone || s.notified || s.completionTimer ||
        !s.text.trim() || activity(s) || hasChild(s) || hasPendingWork(ctx, agents, s, false)) return
    // 审批后的真实短回复不能被永久吞掉；已 armed 的活跃目标额外留出续跑观察窗口，未接力时照常补发完成并替换旧运行卡。
    const baseWait = Math.max(1500, (s.decisionAt ?? 0) + 8000 - Date.now())
    const wait = armedGoal(ctx, agents, s) ? Math.max(baseWait, GOAL_GRACE_MS) : baseWait
    s.completionTimer = setTimeout(() => {
      s.completionTimer = null
      if (disposed || states.get(s.id) !== s || activity(s) || hasChild(s) ||
          hasPendingWork(ctx, agents, s, true)) return
      notify(s, '任务已完成', summary(s.text))
    }, wait)
    s.completionTimer.unref?.()
  }

  function resumeParents(s) {
    let parent = states.get(s.parent)
    for (let depth = 0; parent && depth < states.size; depth++) {
      completeWhenIdle(parent)
      parent = states.get(parent.parent)
    }
  }

  const states = observe(ctx, (s, type, value, finishedParent) => {
    if (type === 'drop') {
      clearTimeout(s.completionTimer)
      s.view = null
      if (last?.target === s) last = undefined
      if (value === 'agent') {
        if (s.child) resumeParents(s)
        render()
      }
      return
    }
    if (type === 'end') {
      // 完成可能先于工具回执。等待回执期间不再发送本轮的运行进度。
      if (activity(s)) {
        if (s.view?.kind === 'running') s.view = null
        return
      }
      s.view = null
      if (s.child) {
        resumeParents(s)
      } else if (s.reason.kind === 'completed') {
        completeWhenIdle(s)
      } else if (s.reason.kind === 'error') {
        notify(s, '❌ 模型请求失败', failureText(s.reason.error ?? s.failure))
      } else if (s.reason.kind !== 'forked' && !s.stoppedFromPhone) {
        const result = RESULTS[s.reason.kind] ?? ['⚠️ 任务异常中断', '点击返回对话查看']
        notify(s, ...result)
      }
      // 只有原卡所属会话结束才需要立即切换，子会话收尾不能抢发主会话的尾项。
      render(last?.target === s)
      return
    }
    if (type === 'start') {
      if (s.child) {
        const parent = states.get(s.parent)
        if (parent) {
          clearTimeout(parent.completionTimer)
          parent.completionTimer = null
        }
        show(s, 'running', '智能体正在调度子任务执行...')
      } else show(s, 'running', '智能体正在分析并执行任务...', true)
      return
    }
    if (type === 'decision') s.decisionAt = Date.now()
    // 正文只用于完成摘要；流式片段和最终正文均不更新运行卡。
    if (type === 'reasoning' || type === 'reset' || type === 'text' || type === 'message') return
    const busy = activity(s)
    if (busy?.kind === 'approval') return render()
    if (busy?.kind === 'ask') return show(s, 'ask', busy.text, true)
    if (type === 'decision') return show(s, 'running', decisionText(value), true)
    if (type === 'tools') {
      // 屏蔽 run_code 外层容器，避免过场闪烁；提问收尾仍照常处理，单步失败不再推送运行卡。
      if (busy?.kind === 'silent') {
        if (s.view?.kind === 'ask') {
          s.view = s.lastRunning ?? null
          render(last?.kind === 'ask')
        }
        return
      }
      // 只忽略本次子调用退回到父容器的切换，不能按文案误伤独立调用。
      const wrapper = finishedParent != null && busy?.id === finishedParent && s.view?.kind === 'running'
      if (busy && !wrapper) return show(s, 'running', busy.text, last?.kind === 'ask')
      // 正文不触发刷新，turn/end、审批和新轮次仍会撤销待发动作。
      if (s.view?.kind === 'ask') {
        s.view = s.lastRunning ?? null
        render(last?.kind === 'ask')
      }
    }
  }, formatTool)

  // 3. 作用域注入 agents 服务，安全、非阻塞地管理 Agent 生命周期
  ctx.inject(['agents'], (agentScope) => {
    agents = agentScope.agents
    const timer = setInterval(() => {
      try {
        // 处理用户点击通知栏「🛑 停止任务」紧急制动
        if (existsSync(CANCEL_FLAG)) {
          unlinkSync(CANCEL_FLAG)
          try {
            const list = agentScope.agents.list()
            for (const ag of list) {
              try {
                if (ag && typeof ag.cancel === 'function') {
                  const s = states.get(ag.id)
                  // APK 已经显示终止卡，不再由标志文件和 turn/end 重复发送。
                  if (s) {
                    s.stoppedFromPhone = true
                    clearTimeout(s.completionTimer)
                  }
                  ag.cancel({ kind: 'user' }, { keepInbox: true })
                }
              } catch {}
            }
          } catch {}
        }
      } catch {}
    }, 3000)

    if (timer && typeof timer.unref === 'function') {
      timer.unref()
    }

    agentScope.on('dispose', () => {
      agents = undefined
      if (timer) clearInterval(timer)
    })
  })

  // approval/asked 和 approval/decided 仅作审计、状态同步；只在实际进入请求链时发一张可操作卡。
  // 旧 APK 的决定文件不含请求 ID，同时只能有一个手机端消费者，其余请求交由 Web 原链路。
  function clearFlags() {
    for (const flag of DECISION_FLAGS) {
      try { if (existsSync(flag)) unlinkSync(flag) } catch { return false }
    }
    return true
  }
  function approvalStatus(fields) {
    try {
      writeFileSync('/root/.dsh/.approval_status.json', JSON.stringify({ ...fields, time: Date.now() }))
    } catch {}
  }
  ctx.on('approval/request', async (req, next) => {
    if (disposed || req.signal?.aborted) return 'cancelled'
    if (owner || !bridgeToken() || !clearFlags()) return next()
    const tool = req.toolName || '敏感操作'
    const reason = req.reason || `模型申请执行 ${tool}，等待安全审批`
    const request = owner = { controller: new AbortController(), presented: false }
    const abort = () => request.controller.abort()
    const { signal } = request.controller
    req.signal?.addEventListener('abort', abort, { once: true })
    clearTimeout(trailingTimer)
    approvalStatus({ active: true, tool, reason })
    post('/app/task/confirm', { title: '⚠️ 危险权限授权申请', text: reason }, () => {
      // Web 可能已在串行队列轮到本卡前给出结果。此时既不弹过期卡，也不撤掉其他卡。
      if (owner !== request || signal.aborted) return false
      request.presented = true
      return true
    })
    let timer, decision = 'unavailable'
    try {
      const phone = new Promise(resolve => {
        signal.addEventListener('abort', () => resolve('cancelled'), { once: true })
        timer = setInterval(() => {
          if (!request.presented || signal.aborted) return
          for (const flag of DECISION_FLAGS) {
            try {
              if (!existsSync(flag)) continue
              const answer = readFileSync(flag, 'utf8').trim()
              if (answer === 'allowed-once' || answer === 'rejected') return resolve(answer)
            } catch {}
          }
        }, 80)
        timer.unref?.()
      })
      const answer = await Promise.race([phone, next()])
      if (disposed || req.signal?.aborted) decision = 'cancelled'
      else if (['allowed-once', 'rejected', 'cancelled', 'unavailable'].includes(answer)) decision = answer
      return decision
    } finally {
      clearInterval(timer)
      req.signal?.removeEventListener('abort', abort)
      abort()
      owner = undefined
      clearFlags()
      approvalStatus({ active: false, decision })
      if (!disposed && request.presented) post('/app/task/confirm/cancel')
    }
  })
  ctx.on('dispose', () => {
    disposed = true
    clearTimeout(trailingTimer)
    if (owner) {
      owner.controller.abort()
      if (owner.presented) void callBridge('/app/task/confirm/cancel')
    }
  })
}
