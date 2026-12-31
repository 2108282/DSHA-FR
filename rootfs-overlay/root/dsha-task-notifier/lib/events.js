// 两个插件可单独安装。随包携带同一份适配器，由 test-task-plugins.mjs 校验四份字节一致。
const TOOL_LABELS = [
  [/^run_code$/, '正在执行代码'],
  [/^(?:mcp__phone__|phone[./:]|dsha[-_]phone)/i, '正在操作手机'],
  [/^(?:read_image|image|screenshot|vision)/i, '正在分析画面'],
  [/^(?:todo|plan)/i, '正在规划任务清单'],
  [/goal/i, '正在管理目标'],
  [/^browser/i, '正在浏览网页'],
  [/^(?:web_search|fetch|web|http|url)/i, '正在联网查资料'],
  [/^schedule/i, '正在管理日程'],
  [/^team_task/i, '正在团队任务'],
  [/^(?:spawn_teammate|send_message|interrupt_agent|wait_agent|list_agents)/i, '正在团队协作'],
  [/^(?:task|agent|subagent|dispatch|workflow|ralph)/i, '正在调度子任务'],
  [/^(?:create_worktree|enter_worktree|exit_worktree|working_directory)/i, '正在切换工作区'],
  [/^job/i, '正在管理作业'],
  [/^present/i, '正在交付文件'],
  [/^(?:review_open|open_code_review)/i, '正在人工审阅'],
  [/^sidebar_open/i, '正在侧栏打开'],
  [/^skill/i, '正在加载技能'],
  [/^(?:tap|input|swipe|dump|launch|screen|scroll)/i, '正在执行屏幕操作'],
  [/^(?:notify|toast|share|clip|vibrate|sensor|location|torch)/i, '正在调用手机功能'],
  [/^(?:write|create.*file|edit|patch|apply)/i, '正在修改文件'],
  [/^(?:read|cat|view|open.*file)/i, '正在读取文件'],
  [/^(?:glob|grep|find|search)/i, '正在搜索文件'],
  [/^(?:bash|shell|command|exec|terminal|shizuku)/i, '正在执行命令'],
]

// 悬浮条默认只用动作标签；通知插件可另行筛选详情。提问单独取可见题干。
function toolLabel(name) {
  return TOOL_LABELS.find(([re]) => re.test(name))?.[1] ?? '正在使用工具'
}

function questionOf(data) {
  if (!/(?:^|__|\.)ask_(?:user(?:_question)?|question)$/.test(data.name)) return ''
  try {
    const args = typeof data.arguments === 'string' ? JSON.parse(data.arguments) : data.arguments
    const q = args?.questions?.[0]
    const text = q?.question || q?.header
    if (typeof text === 'string' && text.trim()) return text.trim().slice(0, 240)
  } catch {}
  return '智能体正在等待你的回答与选择'
}

export function activity(s) {
  if (s.approvals.size) return { kind: 'approval', text: '等待安全审批' }
  const parents = new Set()
  for (const call of s.calls.values()) {
    if (call.question) return { kind: 'ask', text: call.question }
    if (call.parent) parents.add(call.parent)
  }
  // run_code 是纯外层容器：不作展示叶子，也不计入并行工具数；但只要仍在 s.calls 中，仍返回 silent 阻塞提前终态。
  const leaves = [...s.calls.values()].filter(call => !parents.has(call.id))
  const visible = leaves.filter(call => call.name !== 'run_code')
  if (visible.length > 1) return { kind: 'tool', text: `正在执行 ${visible.length} 项工具` }
  if (visible.length) return { kind: 'tool', id: visible[0].id, text: visible[0].label }
  if (leaves.length) return { kind: 'silent' }
  return null
}

export function decisionText(outcome) {
  switch (outcome) {
    case 'allowed-once': return '安全授权已通过，正在继续执行...'
    case 'rejected': return '安全授权已拒绝'
    case 'cancelled': return '安全授权已取消'
    case 'unavailable': return '安全审批不可用'
    default: return '未确认安全审批结果'
  }
}

export function failureText(error) {
  const status = Number.isInteger(error?.status) ? ` (${error.status})` : ''
  const code = /^[A-Z][A-Z0-9_]{1,40}$/.test(error?.code) ? error.code : '网络或服务异常'
  return `${code}${status}`
}

function newTurn(session, turn) {
  const header = session.header || {}
  const parent = header.parentSession ?? session.parentSessionId ?? session.parent?.id ?? session.parent
  return {
    id: session.id ?? session.sessionId ?? session.key, session, turn, parent,
    child: Boolean(parent || header.origin === 'subagent' || header.delegationDepth > 0),
    calls: new Map(), finished: new Set(), approvals: new Set(), decided: new Set(),
    text: '', modern: false, ended: false, seq: -1, index: -1,
  }
}

function resetOutput(s) {
  s.text = ''
  s.failure = undefined
}

// 一个 apply 拥有一个状态表；只监听实时事件，不回放日志、不写入会话。
export function observe(ctx, update, formatTool) {
  const states = new Map()
  function drop(s, cause) {
    states.delete(s.id)
    clearTimeout(s.faultTimer)
    clearTimeout(s.releaseTimer)
    update(s, 'drop', cause)
  }

  function state(session, turn, start = false) {
    const id = session?.id ?? session?.sessionId ?? session?.key
    if (!id) return
    const old = states.get(id)
    if (old) {
      if (start) {
        if (turn != null && old.turn != null && turn <= old.turn) return
        drop(old, 'replace')
      } else {
        if (turn != null && old.turn != null && turn !== old.turn) return
        old.turn ??= turn
        return old
      }
    }
    const s = newTurn(session, turn)
    states.set(id, s)
    return s
  }

  function delta(s, chunk) {
    if (!chunk?.text || typeof chunk.text !== 'string') return
    if (chunk.type === 'text-delta') {
      s.text += chunk.text
      if (s.text.length > 4096) s.text = s.text.slice(-2048)
      update(s, 'text', chunk.text)
    } else if (chunk.type === 'reasoning-delta') {
      update(s, 'reasoning', chunk.text)
    }
  }

  ctx.on('agent/assistant-stream', ({ agent, frame }) => {
    try {
      const s = state(agent.session ?? agent, frame.turn)
      if (!s || s.ended) return
      s.agent = agent
      if (frame.type === 'start') {
        if (s.modern && s.attempt === frame.attemptId) return
        s.attempt = frame.attemptId
        s.index = -1
        s.closed = false
        s.modern = true
        resetOutput(s)
        update(s, 'reset')
        return
      }
      if (s.closed || (s.attempt != null && frame.attemptId !== s.attempt)) return
      if (frame.type === 'end') {
        s.closed = true
        if (frame.outcome?.kind === 'abandoned') {
          resetOutput(s)
          update(s, 'reset')
        }
        return
      }
      if (frame.type !== 'chunk') return
      if (!s.modern) { // 插件在生成中途挂载，可能没收到 start。
        s.modern = true
        s.attempt = frame.attemptId
        resetOutput(s)
        update(s, 'reset')
      }
      if (frame.index != null && frame.index <= s.index) return
      s.index = frame.index ?? s.index
      delta(s, frame.chunk)
    } catch {} // 观察器不能把异常传回 agent 主循环。
  })

  function finish(s, reason) {
    clearTimeout(s.faultTimer)
    s.ended = true
    s.reason = reason ?? { kind: 'completed' }
    if (s.reason.kind !== 'completed') {
      s.calls.clear()
      s.approvals.clear()
    }
    s.finished.clear()
    s.decided.clear()
    // 长驻后端不永久强引用已经结束的会话及其历史。留出终态去重、冷却和子任务窗口。
    s.releaseTimer = setTimeout(() => {
      if (states.get(s.id) === s) drop(s, 'expire')
    }, 300_000)
    s.releaseTimer.unref?.()
    update(s, 'end')
  }

  ctx.on('session/event', (session, event) => {
    try {
      const { type, data = {} } = event
      if (!/^(turn\/(start|end)|step\/start|assistant\/(chunk|message|attempt)|tool\/(call|result|ptc-dispatch(-start)?)|approval\/(asked|decided))$/.test(type)) return
      const s = state(session, data.turn, type === 'turn/start')
      if (!s || (event.seq != null && event.seq <= s.seq)) return
      s.seq = event.seq ?? s.seq
      if (s.ended && type !== 'tool/result' && type !== 'tool/ptc-dispatch' && type !== 'approval/decided') return
      switch (type) {
        case 'turn/start': return update(s, 'start')
        case 'step/start':
          resetOutput(s)
          return update(s, 'reset')
        case 'assistant/chunk':
          if (!s.modern) delta(s, data.chunk)
          return
        case 'assistant/message': {
          const content = data.message?.content
          const text = typeof content === 'string' ? content : content?.filter(b => b.type === 'text').map(b => b.text).join('')
          resetOutput(s)
          if (!data.interrupted && text) {
            s.text = text.slice(0, 4096)
            update(s, 'message', text)
          } else update(s, 'reset')
          return
        }
        case 'assistant/attempt': {
          // 失败的 attempt 仍可重试；只保留原因，终态以 turn/end 为准。
          resetOutput(s)
          const last = data.stream?.findLast(r => r.chunk?.type === 'finish')
          s.failure = last?.chunk.reason?.failure
          return update(s, 'reset')
        }
        case 'tool/call':
        case 'tool/ptc-dispatch-start': {
          const id = data.subCallId ?? data.callId ?? data.name
          if (s.calls.has(id) || s.finished.has(id)) return
          resetOutput(s)
          const label = toolLabel(data.name)
          s.calls.set(id, { id, name: data.name, parent: data.parentCallId ?? data.rootCallId,
            label: formatTool?.(data, label) ?? label, question: questionOf(data) })
          return update(s, 'tools')
        }
        case 'tool/result':
        case 'tool/ptc-dispatch': {
          const id = data.subCallId ?? data.message?.toolCallId ?? data.callId ?? data.name
          const call = s.calls.get(id)
          if (!call) return
          s.calls.delete(id)
          s.finished.add(id)
          const failed = Boolean(data.isError || data.message?.isError || data.error)
          return update(s, s.ended ? 'end' : 'tools', failed, call.parent)
        }
        case 'approval/asked': {
          const id = data.id ?? data.callId ?? 'legacy'
          if (s.approvals.has(id) || s.decided.has(id)) return
          s.approvals.add(id)
          return update(s, 'approval')
        }
        case 'approval/decided': {
          const id = data.id ?? data.callId ?? 'legacy'
          if (s.decided.has(id) || (s.ended && !s.approvals.has(id))) return
          s.approvals.delete(id)
          s.decided.add(id)
          return update(s, s.ended ? 'end' : 'decision', data.outcome ?? data.decision)
        }
        case 'turn/end': return finish(s, data.reason)
      }
    } catch {}
  })

  // agent/error 通常先于同轮 turn/end；只有持久终态缺失时才补报一次。
  ctx.on('agent/error', ({ agent, turn, error }) => {
    try {
      const s = state(agent.session ?? agent, turn)
      if (!s || s.ended || s.faultTimer) return
      s.faultTimer = setTimeout(() => {
        if (states.get(s.id) === s && !s.ended) finish(s, { kind: 'error', error })
      }, 1500)
      s.faultTimer.unref?.()
    } catch {}
  })
  ctx.on('agent/disposed', ({ agent }) => {
    const s = states.get(agent?.id ?? agent?.session?.id)
    if (s) drop(s, 'agent')
  })
  ctx.on('dispose', () => { for (const s of states.values()) drop(s, 'dispose') })
  return states
}
