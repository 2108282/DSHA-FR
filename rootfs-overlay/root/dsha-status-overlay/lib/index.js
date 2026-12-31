/**
 * dsh-status-overlay —— 把 agent 正在生成的内容实时送到手机屏幕顶部的悬浮条上，
 * 像音乐软件的歌词那样流式滚动；工具调用则显示成「正在执行命令」这类人话。
 *
 * 数据流：
 *   session/event + agent/assistant-stream → 节流合并 → 3095/app/overlay → App 侧 OverlayController
 *
 * 几个刻意的设计：
 *
 * 1) **不写模块级 `inject`**。模块级 inject 是硬依赖，缺服务就让 entry 永远 pending，
 *    dsh 会判定「1 entry did not activate」→ **整棵 plugin tree 加载失败**，Web 起不来。
 *    内置的 device-shell-guide 0.1.9 栽过这一次，三个用户的 Web 直接打不开。
 *    这个插件只用 ctx.on，不需要任何服务，那就一个都不声明。
 *
 * 2) **发「当前应显示的整行」而不是增量**。悬浮条只有一行、只显示尾部若干字，
 *    发整行是幂等的：丢一次包下一次就自动对上；发增量则一旦丢包就永久错位。
 *
 * 3) **节流 + 冷却**。流式 token 一秒几十个，每个都发一次 HTTP 纯属烧电，
 *    所以合并到 FLUSH_MS 一次；而用户没开这个功能（DISABLED）或没给悬浮窗权限
 *    （NO_PERMISSION）时进入长冷却，别对着一个关着的门一直敲。
 *
 * 4) **多实例**：dsh 可以同时跑多个会话，各自都在吐字。按 session 分桶、各带一个短标识
 *    交给 App 侧渲染，否则两路输出会交织成乱码。
 *
 * 5) **一个异常都不能冒出去**。这是个「顺带好看」的功能，绝不能影响 agent 干活 ——
 *    所有 IO 与解析都包在 try/catch 里，失败就静默降级。
 */
import { readFileSync } from 'node:fs'
import { activity, decisionText, failureText, observe } from './events.js'

/** 桥地址（App 侧只监听回环，容器与宿主共享网络命名空间，所以直接连得上）。 */
const BRIDGE = 'http://127.0.0.1:3095/app/overlay'
const TOKEN_PATH = '/root/.dsh/.bridge_token'
/** 合并窗口：120ms 一次，肉眼看起来仍是连续流动的。 */
const FLUSH_MS = 120
/** 插件侧只做粗截断（防 URL 编码后过长），真正的行数由 App 侧按用户配置决定 ——
 *  插件不知道用户把「最多显示几行」调成了几。上限给得比显示所需大得多是故意的：
 *  App 那边按显示宽度切行，切分点只取决于文本开头，开头一变所有行就重排。 */
const MAX_CHARS = 1200
/** 超限时一次砍到这个长度，而不是逐字砍 —— 见 tail() 的注释。 */
const KEEP_CHARS = 800
/** 功能关闭 / 没权限时的冷却时长。 */
const COOLDOWN_MS = 60_000
/** 思考过程被 App 拒掉后隔多久再试一次 —— 那个开关随时可能被打开，不能一拒就永久闭嘴。 */
const REASONING_RETRY_MS = 60_000
/** 单次请求超时：桥就在本机，1.5 秒都不该等。 */
const TIMEOUT_MS = 1500

let token
function bridgeToken() {
  if (token) return token
  try {
    token = readFileSync(TOKEN_PATH, 'utf8').trim()
  } catch {
    token = ''    // 桥没起来 / 桌面环境：整个功能静默停用
  }
  return token
}

let cooldownUntil = 0
/** App 侧回了 SKIP_REASONING（用户当时不想看思考过程）→ 暂停这一类到这个时间点。
 *  **带时效而不是永久**：开关是随时可改的，写成永久的话用户之后在配置页打开
 *  「显示思考过程」，插件仍然一条都不发，非得重启 dsh 才恢复 —— 真机上报的
 *  「思考内容无法显示」就是这个。 */
let skipReasoningUntil = 0

/** 压成单行并限长。
 *
 *  **不能逐字截**：App 侧按显示宽度把这段文本切成固定的行、再取最后几行，切分点只取决于
 *  文本开头。每来一个字就把开头砍掉一个字的话，所有行都会重排 —— 那正是用户报的
 *  「最前端文字不停滚走、可读性很差」。所以超限时一次砍到 KEEP_CHARS，并尽量从词边界
 *  开始，把重排频率从「每个字一次」降到「几百个字一次」。 */
function tail(s) {
  const one = String(s || '').replace(/\s+/g, ' ').trimStart()
  if (one.length <= MAX_CHARS) return one
  let from = one.length - KEEP_CHARS
  const sp = one.indexOf(' ', from)
  if (sp > 0 && sp - from < 40) from = sp + 1
  return one.slice(from)
}

async function send(key, kind, text) {
  const tok = bridgeToken()
  if (!tok) return
  if (Date.now() < cooldownUntil) return
  try {
    const url = `${BRIDGE}?` + new URLSearchParams({ kind, session: key, text: text || '' })
    const res = await fetch(url, {
      headers: { 'X-Token': tok },
      signal: AbortSignal.timeout(TIMEOUT_MS),
    })
    const body = (await res.text()).trim()
    if (body === 'DISABLED' || body === 'NO_PERMISSION') {
      // 用户没开这个功能或没授权 —— 进冷却，别一直敲一扇关着的门
      cooldownUntil = Date.now() + COOLDOWN_MS
    } else if (body === 'SKIP_REASONING') {
      // 功能开着，只是这会儿不看思考过程：别整段冷却，只停这一类，而且**要带时效**
      skipReasoningUntil = Date.now() + REASONING_RETRY_MS
    }
  } catch {
    // 桥没起、超时、被拒：这功能不重要，静默降级
    cooldownUntil = Date.now() + 5000
  }
}

/** 发整行，合并窗口保留最后一种内容。切换提问/工具/轮次时必须同时丢弃旧定时器。 */
export function apply(ctx) {
  const report = reportPluginStates(ctx)
  const pending = new Map()
  function display(s, kind, text = '') {
    clearTimeout(s.timer)
    s.timer = null
    if (s.lastKind === kind && s.lastText === text) return
    s.lastKind = kind
    s.lastText = text
    // 同一会话串行投递；慢请求期间只留最后一行，不积压 token，也不让旧行盖住 clear。
    const previous = pending.get(s.id)
    const line = { kind, text }
    pending.set(s.id, line)
    if (previous) return
    void (async () => {
      for (;;) {
        const current = pending.get(s.id)
        await send(s.id, current.kind, current.text)
        if (current.finish && pending.get(s.id) === current) await send(s.id, 'done', '')
        if (pending.get(s.id) === current) {
          pending.delete(s.id)
          break
        }
      }
    })()
  }

  function schedule(s, kind, text) {
    s.next = { kind, text }
    if (s.timer) return
    s.timer = setTimeout(() => display(s, s.next.kind, s.next.text), FLUSH_MS)
    s.timer.unref?.()
  }

  observe(ctx, (s, type, value) => {
    if (type === 'drop') {
      clearTimeout(s.timer)
      clearTimeout(s.fade)
      if (s.lastKind && (!s.ended || s.fade || pending.has(s.id))) display(s, 'clear')
      return
    }
    if (type === 'start' || type === 'reset') {
      clearTimeout(s.timer)
      s.timer = null
      s.line = s.think = ''
      return
    }
    const busy = activity(s)
    if (busy?.kind === 'approval') {
      // 确认界面与悬浮条共用窗口，clear 也会隐藏确认按钮。
      clearTimeout(s.timer)
      s.timer = null
      return
    }
    if (busy?.kind === 'ask') {
      s.line = s.think = ''
      display(s, 'clear')
      return
    }
    if (type === 'decision') {
      display(s, 'tool', decisionText(value))
      return
    }
    if (type === 'tools') {
      if (busy?.kind === 'silent') {
        if (value) display(s, 'tool', '⚙ 工具执行失败，正在处理')
        return
      }
      s.line = s.think = ''
      const label = busy?.text ?? (value ? '工具执行失败，正在处理' : '正在生成回复')
      if (busy) display(s, 'tool', `⚙ ${label}`)
      else schedule(s, 'tool', `⚙ ${label}`)
      return
    }
    if (busy) return
    if (type === 'text' || type === 'message') {
      s.line = tail((type === 'text' ? s.line || '' : '') + value)
      schedule(s, 'text', s.line)
    } else if (type === 'reasoning' && Date.now() >= skipReasoningUntil) {
      s.think = tail(s.think + value)
      schedule(s, 'reasoning', s.think)
    } else if (type === 'end') {
      if (s.reason.kind === 'error') {
        const detail = failureText(s.reason.error ?? s.failure)
        display(s, 'tool', `❌ 模型请求失败: ${detail}`)
        s.fade = setTimeout(() => { s.fade = null; display(s, 'done') }, 3500)
        s.fade.unref?.()
      } else if (s.reason.kind === 'completed' && (s.line || s.text)) {
        // APK 的 done 仅让上一行淡出，不使用其 text。先保证最后 120ms 的正文落地。
        const final = tail(s.line || s.text)
        display(s, 'text', final)
        const last = pending.get(s.id)
        if (last) last.finish = true
        else display(s, 'done')
      } else display(s, 'clear')
    }
  })
  ctx.on('dispose', () => clearTimeout(report))
}

/**
 * 把「插件真实加载状态」报给 App 的 3095 桥。
 *
 * 为什么需要它：**注册进 profile 不等于加载成功**。cordis 的 PENDING 是最隐蔽的一种状态 ——
 * 插件 inject 的服务没有提供者时它就停在那儿，而且**不报错**（那是合法状态，服务可能稍后
 * 才挂载），于是插件静静地什么都不做。官方教程把「插件什么都没干也没报错 → 去看 fiber
 * 状态」当作标准诊断法，而 App 侧只能读 profile 的 package.json，永远看不到这一层。
 * 「插件装了没反应」缺的就是这份证据。
 *
 * 全程宽容：registry 的形状随 cordis 版本可能变，取不到就少报一点，绝不影响悬浮条本身。
 */
function collectPluginStates(ctx) {
  const loaded = []
  const failed = []
  try {
    const reg = ctx && ctx.registry
    const iter = reg && typeof reg.entries === 'function' ? reg.entries() : reg
    for (const entry of iter || []) {
      const runtime = Array.isArray(entry) ? entry[1] : entry
      if (!runtime) continue
      const nm = runtime.name || (runtime.callback && runtime.callback.name)
      if (!nm) continue
      let fibers = []
      try {
        fibers = runtime.fibers ? Array.from(runtime.fibers) : []
      } catch (e) {
        fibers = []
      }
      if (!fibers.length) {
        failed.push(nm + ':无活动实例')
        continue
      }
      let ok = false
      let why = ''
      for (const f of fibers) {
        const raw = f && f.state !== undefined ? f.state : ''
        const st = String(raw).toLowerCase()
        // 新版 3 是 FAILED，不是 ACTIVE。旧版没有 isReady 时才回退到状态值。
        if (typeof f?.isReady === 'boolean' ? f.isReady : st === 'active' || st === '2') {
          ok = true
          break
        }
        why = st || '未知'
      }
      if (ok) loaded.push(nm)
      else failed.push(nm + ':' + why)
    }
  } catch (e) {
    // registry 结构对不上就别报了：少一份诊断信息可以接受，插件本身出问题不行
  }
  return { loaded, failed }
}

function reportPluginStates(ctx) {
  const T = bridgeToken()
  if (!T) return
  // 延后再报：apply 阶段别的插件可能还在 LOADING，太早报会把它们全算成没加载起来
  const timer = setTimeout(() => {
    try {
      const st = collectPluginStates(ctx)
      if (!st.loaded.length && !st.failed.length) return
      const url = 'http://127.0.0.1:3095/app/plugins'
        + '?loaded=' + encodeURIComponent(st.loaded.join(','))
        + '&failed=' + encodeURIComponent(st.failed.join(','))
        + '&token=' + encodeURIComponent(T)
      fetch(url, { signal: AbortSignal.timeout(TIMEOUT_MS) }).catch(() => {})
    } catch (e) {
      // 上报失败不影响任何既有功能
    }
  }, 8000)
  timer.unref?.()
  return timer
}
