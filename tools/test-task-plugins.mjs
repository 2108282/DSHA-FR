import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { registerHooks } from 'node:module'
import { setImmediate as flush } from 'node:timers/promises'
import test from 'node:test'

const root = new URL('../rootfs-overlay/root/', import.meta.url)
const lite = new URL('../lite-update/rootfs-overlay/root/', import.meta.url)
const overlay = 'dsha-status-overlay'
const notifier = 'dsha-task-notifier'

// 在导入生产入口前隔离 node:fs；严禁触碰实际桥令牌、取消标志和审批文件。
const files = globalThis.__taskTestFiles = new Map()
const hooks = registerHooks({
  resolve(name, context, next) {
    if (name !== 'node:fs' || !context.parentURL?.startsWith(root.href)) return next(name, context)
    const mock = `
      const files = globalThis.__taskTestFiles
      export const readFileSync = key => files.get(key)
      export const writeFileSync = (key, value) => files.set(key, value)
      export const existsSync = key => files.has(key)
      export const unlinkSync = key => files.delete(key)
    `
    return { shortCircuit: true, url: 'data:text/javascript,' + encodeURIComponent(mock) }
  },
})
const { apply: mountOverlay } = await import(new URL(`${overlay}/lib/index.js`, root))
const { apply: mountNotifier } = await import(new URL(`${notifier}/lib/index.js`, root))
hooks.deregister()

test('Full / Lite: 两个独立发行包结构、注册、版本和适配器完全一致', () => {
  for (const [dir, name, version] of [[overlay, 'dsh-status-overlay', '0.2.0'], [notifier, 'dsh-task-notifier', '0.3.0']]) {
    for (const base of [root, lite]) {
      const folder = new URL(`${dir}/`, base)
      assert.deepEqual(readdirSync(folder, { recursive: true }).sort(),
        ['cordis.patch.yml', 'lib', 'lib/events.js', 'lib/index.js', 'package.json'])
      const pkg = JSON.parse(readFileSync(new URL('package.json', folder)))
      assert.equal(pkg.version, version)
      assert.equal(pkg.name, name)
      assert.equal(pkg.main, 'lib/index.js')
      assert.ok(readFileSync(new URL(pkg.dsh.bundle.patch, folder), 'utf8').includes(`name: '${name}'`))
      for (const file of ['lib/index.js', 'lib/events.js', 'package.json', 'cordis.patch.yml']) {
        assert.deepEqual(readFileSync(new URL(file, folder)), readFileSync(new URL(`${dir}/${file}`, root)))
      }
    }
  }
  assert.deepEqual(readFileSync(new URL(`${overlay}/lib/events.js`, root)), readFileSync(new URL(`${notifier}/lib/events.js`, root)))
})

function mount(t, response = () => 'OK') {
  files.clear()
  files.set('/root/.dsh/.bridge_token', 'fixture')
  t.mock.timers.enable({ apis: ['Date', 'setInterval', 'setTimeout'], now: 100000 })
  const sent = [], hooks = new Map(), agents = new Map(), projections = new Map()
  const goalViews = new Map()
  const services = { goals: { get: agent => goalViews.get(agent.id) } }
  t.mock.method(globalThis, 'fetch', async url => {
    const { pathname: path, searchParams: params } = new URL(url)
    assert.equal(params.get('token') ?? 'fixture', 'fixture')
    const data = { path, ...Object.fromEntries(params) }
    sent.push(data)
    return { ok: true, text: async () => response(data) }
  })
  const ctx = {
    agents: { get: id => agents.get(id), list: () => [...agents.values()] },
    sessionProjections: { stateOf: (session, key) => projections.get(session.id)?.[key] },
    get: name => services[name],
    registry: new Map([['a', { name: 'active', fibers: new Set([{ isReady: true }]) }],
      ['b', { name: 'failed', fibers: new Set([{ isReady: false, state: 3 }]) }],
      ['c', { name: 'legacy', fibers: [{ state: 2 }] }]]),
    on(name, listener) {
      if (!hooks.has(name)) hooks.set(name, [])
      hooks.get(name).push(listener)
    },
    inject(_keys, fn) { fn(this) },
  }
  mountOverlay(ctx)
  mountNotifier(ctx)
  function emit(name, ...args) { return (hooks.get(name) ?? []).map(fn => fn(...args)).at(-1) }
  function dispose() { emit('dispose'); hooks.clear() }
  t.after(async () => { dispose(); await flush() })
  function session(id = 'root', header = {}) {
    const session = { id, header }
    const agent = { id, session, status: 'idle' }
    agents.set(id, agent)
    const projection = {}
    projections.set(id, projection)
    const setGoal = g => (g ? goalViews.set(id, g) : goalViews.delete(id))
    let seq = 0, turn = 0
    const event = (type, data = {}) => emit('session/event', session, { type, data, seq: ++seq })
    const start = () => event('turn/start', { turn: ++turn })
    const frame = (type, data = {}) => emit('agent/assistant-stream', { agent, frame: { type, attemptId: `id${turn}`, ...data } })
    const text = text => event('assistant/chunk', { chunk: { type: 'text-delta', text } })
    const message = text => event('assistant/message', { turn, message: { content: [{ type: 'text', text }] } })
    const end = (kind = 'completed', error) => event('turn/end', { turn, reason: { kind, error } })
    start()
    return { start, agent, event, frame, text, message, end, projection, setGoal }
  }
  const by = path => sent.filter(item => item.path === `/app/${path}`)
  const lines = () => by('overlay')
  const results = () => by('notify')
  const tick = async ms => { await flush(); t.mock.timers.tick(ms); await flush() }
  return { sent, emit, dispose, session, by, lines, results, tick }
}

test('旧模式分片保留分词空格，短消息在 120ms 内结束也先发最终正文再淡出', async t => {
  const h = mount(t), s = h.session()
  s.text('hello '); s.text('world')
  await h.tick(120)
  assert.equal(h.lines().at(-1).text, 'hello world')
  s.message('最终正文'); s.end(); s.end()
  await h.tick(1500)
  assert.deepEqual(h.lines().slice(-2).map(x => [x.kind, x.text]), [['text', '最终正文'], ['done', '']])
  assert.deepEqual(h.results().map(x => x.text), ['最终正文'])
})

test('新流按 attempt/index 去重，兼容双发，思考不污染正文，最终内容覆盖增量', async t => {
  const h = mount(t), s = h.session()
  s.frame('start', { turn: 1, step: 1 })
  const chunk = (index, text, type = 'text-delta') => s.frame('chunk', { index, chunk: { type, text } })
  chunk(0, '思考', 'reasoning-delta'); await h.tick(120)
  assert.equal(h.lines().at(-1).kind, 'reasoning')
  chunk(1, '哈'); s.text('哈'); chunk(1, '哈'); chunk(2, '哈')
  await h.tick(2000)
  assert.equal(h.lines().at(-1).text, '哈哈')
  assert.deepEqual(h.by('task/running').map(x => x.text), ['智能体正在分析并执行任务...'])
  s.message('正确'); s.frame('end', { outcome: { kind: 'committed' } }); chunk(3, '迟到'); s.end()
  await h.tick(2000)
  assert.deepEqual(h.results().map(r => r.text), ['正确'])
})

test('回复生成时保留运行卡且不发正文，下一动作和完成摘要照常通知', async t => {
  const h = mount(t), s = h.session()
  s.event('tool/call', { name: 'read', callId: 'read' }); await h.tick(2100)
  const before = h.by('task/running')
  assert.equal(before.at(-1).text, '正在读取文件')
  s.event('tool/result', { callId: 'read' }); await h.tick(2300)
  s.text('半截回复'); await h.tick(2500)
  s.message('这段也不预览'); await h.tick(2200)
  assert.deepEqual(h.by('task/running'), before)
  assert.equal(h.by('task/cancel').length + h.results().length, 0)
  s.event('tool/call', { name: 'edit', callId: 'edit' }); await h.tick(1)
  assert.equal(h.by('task/running').at(-1).text, '正在修改文件')
  s.event('tool/result', { callId: 'edit' }); s.message('最终结果'); await h.tick(3000)
  assert.equal(h.by('task/running').length, before.length + 1)
  s.end(); await h.tick(1500)
  assert.deepEqual(h.results().map(x => x.text), ['最终结果'])
})

test('短工具保留窗口尾项：1999ms 不刷新，2000ms 只发动作，生成的正文保持静默', async t => {
  const h = mount(t), s = h.session()
  await h.tick(100)
  s.event('tool/call', { name: 'read', callId: 'fast', arguments: '{"file_path":"src/a.js"}' }); await h.tick(100)
  s.event('tool/result', { callId: 'fast' }); s.text('正文'); await h.tick(1799)
  assert.deepEqual(h.by('task/running').map(x => x.text), ['智能体正在分析并执行任务...'])
  assert.equal(h.lines().at(-1).text, '正文')
  await h.tick(1)
  assert.equal(h.by('task/running').at(-1).text, '正在读取文件: src/a.js')
  s.message('最终正文'); await h.tick(5000)
  assert.equal(h.by('task/running').length, 2)
  assert.doesNotMatch(JSON.stringify(h.lines()), /src\/a\.js/)
})

test('连续动作不重置两秒窗口；同类不同文件会刷新，新一轮与终态不补发旧动作', async t => {
  const h = mount(t), s = h.session()
  const run = (name, callId, args) => {
    s.event('tool/call', { name, callId, arguments: args })
    s.event('tool/result', { message: { toolCallId: callId } })
  }
  await h.tick(300); run('read', 'a', {file_path: 'a.js'})
  await h.tick(600); run('grep', 'b', {pattern: 'Notification'})
  await h.tick(900); run('edit', 'c', {file_path: 'b.js', new_string: 'SECRET'})
  await h.tick(199); assert.equal(h.by('task/running').length, 1)
  await h.tick(1); assert.equal(h.by('task/running').at(-1).text, '正在修改文件: b.js')
  run('edit', 'd', {file_path: 'c.js'}); await h.tick(2000)
  assert.equal(h.by('task/running').at(-1).text, '正在修改文件: c.js')
  run('bash', 'e', {command: 'git status'}); await h.tick(10)
  s.message('完成'); s.end(); await h.tick(2100)
  assert.equal(h.results().length, 1)
  assert.equal(h.by('task/running').length, 3)
  s.start(); await h.tick(10); run('read', 'old', {path: 'old.js'}); s.start(); await h.tick(2500)
  assert.doesNotMatch(JSON.stringify(h.sent), /old\.js|SECRET/)
})

test('子会话结束或释放不能提前发出主会话的尾项', async t => {
  const h = mount(t), s = h.session()
  await h.tick(100)
  s.event('tool/call', { name: 'edit', callId: 'e', arguments: { file_path: 'src/a.js' } })
  s.event('tool/result', { callId: 'e' })
  const child = h.session('sub', { parentSession: s.agent.id })
  await h.tick(100); child.end(); await h.tick(100)
  h.emit('agent/disposed', { agent: child.agent }); await h.tick(1699)
  assert.equal(h.by('task/running').length, 1)
  await h.tick(1)
  assert.equal(h.by('task/running').at(-1).text, '正在修改文件: src/a.js')
})

test('终态先于工具回执时不再补发运行通知，仍等回执再发结果', async t => {
  const h = mount(t), s = h.session()
  await h.tick(100)
  s.event('tool/call', { name: 'read', callId: 'r', arguments: { file_path: 'late.js' } })
  s.message('最终结果'); s.end(); await h.tick(2100)
  assert.equal(h.by('task/running').length, 1)
  assert.equal(h.results().length, 0)
  s.event('tool/result', { callId: 'r' }); await h.tick(1500)
  assert.deepEqual(h.results().map(r => r.text), ['最终结果'])
})

test('独立的代码调用保持静默，不冲掉上一个动作、不计入并行数，但仍阻止提前终态', async t => {
  const h = mount(t), s = h.session()
  await h.tick(100)
  s.event('tool/call', { name: 'read', callId: 'a', arguments: { file_path: 'src/a.js' } })
  s.event('tool/call', { name: 'run_code', callId: 'r' })
  await h.tick(2000)
  assert.equal(h.by('task/running').at(-1).text, '正在读取文件: src/a.js')
  s.event('tool/result', { callId: 'a' }); await h.tick(2100)
  assert.equal(h.by('task/running').at(-1).text, '正在读取文件: src/a.js')
  s.message('最终结果'); s.end(); await h.tick(2000)
  assert.equal(h.results().length, 0)
  s.event('tool/result', { callId: 'r' }); await h.tick(1500)
  assert.deepEqual(h.results().map(r => r.text), ['最终结果'])
})

test('model / provider 从 agent.model.current 与 modelSelection 投影透传，缺失时不传', async t => {
  const h = mount(t), s = h.session()
  s.agent.model = { current: () => ({ provider: 'anthropic', model: 'claude-sonnet-4' }) }
  s.event('tool/call', { name: 'read', callId: 'r1', arguments: { file_path: 'a.js' } })
  await h.tick(2000)
  assert.equal(h.by('task/running').at(-1).provider, 'anthropic')
  assert.equal(h.by('task/running').at(-1).model, 'claude-sonnet-4')
  s.event('tool/result', { callId: 'r1' })
  s.agent.model = { current: () => undefined }
  s.projection.modelSelection = { lastUsed: { provider: 'deepseek', model: 'deepseek-chat' } }
  s.event('tool/call', { name: 'read', callId: 'r2', arguments: { file_path: 'a.js' } })
  await h.tick(2000)
  assert.equal(h.by('task/running').at(-1).provider, 'deepseek')
  assert.equal(h.by('task/running').at(-1).model, 'deepseek-chat')
  s.event('tool/result', { callId: 'r2' })
  s.message('完成'); s.end(); await h.tick(1600)
  assert.equal(h.results().at(-1).provider, 'deepseek')
  assert.equal(h.results().at(-1).model, 'deepseek-chat')
})

test('模型缺失时不附带 provider/model 参数，保持向后兼容', async t => {
  const h = mount(t), s = h.session()
  await h.tick(100)
  s.event('tool/call', { name: 'bash', callId: 'b', arguments: { command: 'git status' } })
  await h.tick(2000)
  assert.equal('provider' in h.by('task/running').at(-1), false)
  assert.equal('model' in h.by('task/running').at(-1), false)
})

test('PTC 包装器收尾不覆盖短子调用；命令只显示命令和安全子命令', async t => {
  const h = mount(t), s = h.session()
  await h.tick(100)
  s.event('tool/call', { name: 'run_code', callId: 'r', arguments: {code: 'SECRET'} })
  s.event('tool/ptc-dispatch-start', { parentCallId: 'r', subCallId: 'b', name: 'bash', arguments: {command: 'git status -- SECRET'} })
  s.event('tool/ptc-dispatch', { subCallId: 'b' }); s.event('tool/result', { callId: 'r' })
  await h.tick(1900)
  assert.equal(h.by('task/running').at(-1).text, '正在运行命令: git status')
  assert.doesNotMatch(JSON.stringify(h.sent), /SECRET/)
})

test('通知详情按工具白名单选取；不展示口令、脚本、手机输入、原始 URL 和返回内容', async t => {
  const h = mount(t), s = h.session()
  await h.tick(10)
  let seq = 0
  for (const [name, args, expected] of [
    ['grep', {pattern:'Notification'}, '正在搜索文件: Notification'],
    ['apply_patch', {input: '*** Begin Patch\n*** Update File: src/模块.js\n@@\n+SECRET\n*** End Patch'}, '正在修改文件: src/模块.js'],
    ['apply_patch', {input: '*** Begin Patch\n*** Update File: .env\n@@\n+SECRET\n*** End Patch'}, '正在修改文件'],
    ['apply_patch', {input: '*** Begin Patch\n*** Delete File: first.js\n*** Add File: next.js\n+SECRET\n*** End Patch'}, '正在修改文件'],
    ['read_image', {file_path:'image.png'}, '正在分析画面: image.png'],
    ['web_search', {queries:['HyperOS 通知','SECRET']}, '正在联网查资料: HyperOS 通知'],
    ['web_fetch', {url:'https://example.org/path?key=SECRET'}, '正在联网查资料: example.org'],
    ['skill', {name:'dsh-doc'}, '正在加载技能: dsh-doc'],
    ['read', {file_path:'/root/.env'}, '正在读取文件'],
    ['edit', {file_path:'api_token_SECRET', old_string:'SECRET'}, '正在修改文件'],
    ['bash', {command:'curl -H "' + 'Auth' + 'orization' + ': ' + 'Bea' + 'rer' + ' SECRET"'}, '正在运行命令: curl'],
    ['web_search', {queries:['密码 SECRET']}, '正在联网查资料'],
    ['mcp__phone__type', {text:'SECRET'}, '正在执行屏幕操作'],
    ['write', '{bad SECRET', '正在修改文件'],
    ['spawn_teammate', {name:'helper'}, '正在创建团队'],
    ['send_message', {agent:'helper', message:'hi'}, '正在处理子任务'],
    ['interrupt_agent', {agent:'helper'}, '正在处理子任务'],
    ['wait_agent', {timeout_ms:10000}, '正在处理子任务'],
    ['list_agents', {}, '正在处理子任务'],
    ['subagent', {description:'check', prompt:'SECRET'}, '正在处理子任务'],
  ]) {
    const callId = `${name}-${++seq}`
    s.event('tool/call', { name, callId, arguments: args })
    s.event('tool/result', { callId, content: 'SECRET' })
    await h.tick(2000)
    assert.equal(h.by('task/running').at(-1).text, expected)
  }
  assert.doesNotMatch(JSON.stringify(h.sent), /SECRET|\.env|Bearer|https:/)
})

test('审批覆盖窗口内待发的操作，授权后不重放；PTC 失败不冒充整轮失败', async t => {
  const h = mount(t), s = h.session()
  await h.tick(100)
  s.event('tool/call', { name: 'run_code', callId: 'r' })
  s.event('tool/ptc-dispatch-start', { name: 'read', parentCallId: 'r', subCallId: 'a', arguments: {file_path: 'before.js'} })
  s.event('approval/asked', { id: 'p' }); await h.tick(2400)
  assert.equal(h.by('task/running').length, 1)
  s.event('approval/decided', { id: 'p', outcome: 'allowed-once' }); await h.tick(1)
  s.event('tool/ptc-dispatch', { subCallId: 'a', isError: true }); s.event('tool/result', { callId: 'r' })
  await h.tick(1998)
  assert.match(h.by('task/running').at(-1).text, /授权已通过/)
  await h.tick(1)
  assert.match(h.by('task/running').at(-1).text, /授权已通过/)
  assert.doesNotMatch(JSON.stringify(h.by('task/running')), /工具执行失败/)
  assert.ok(h.by('overlay').some(m => m.text.includes('工具执行失败')))
  assert.doesNotMatch(JSON.stringify(h.sent), /before[.]js/)
  assert.equal(h.results().length, 0)
})

test('提问结束后恢复原运行卡，不让旧提问阻塞后续工具通知', async t => {
  const h = mount(t), s = h.session()
  await h.tick(1)
  s.event('tool/call', { name: 'ask_user_question', callId: 'q' }); await h.tick(10)
  s.event('tool/result', { callId: 'q' }); await h.tick(10)
  assert.equal(h.by('task/ask').length, 1)
  assert.equal(h.by('task/running').length, 2)
  assert.equal(h.by('task/running')[1].text, h.by('task/running')[0].text)
  s.event('tool/call', { name: 'bash', callId: 'b' }); await h.tick(2100)
  assert.equal(h.by('task/running').at(-1).text, '正在运行命令')
})

test('PTC 多层并行只计叶子，工具参数、代码、图片和返回体不外发', async t => {
  const h = mount(t), s = h.session()
  const call = (id, parent, name) => s.event('tool/ptc-dispatch-start', { rootCallId: 'r', parentCallId: parent, subCallId: id, name, arguments: { token: 'SECRET' } })
  const done = (id, isError = false) => s.event('tool/ptc-dispatch', { subCallId: id, isError, content: 'data:image/jpeg;base64,SECRET' })
  s.event('tool/call', { callId: 'r', name: 'run_code', arguments: '{"code":"SECRET"}' }); await h.tick(1)
  call('c', 'r', 'run_code'); call('a', 'c', 'read'); call('a', 'c', 'read'); await h.tick(1)
  assert.match(h.lines().at(-1).text, /正在读取文件/)
  call('b', 'r', 'mcp__phone__screen'); await h.tick(2000)
  assert.match(h.by('task/running').at(-1).text, /2 项/)
  done('a', true); done('c'); await h.tick(2000)
  assert.match(h.lines().at(-1).text, /手机/)
  done('b'); done('b'); s.event('tool/result', { message: { toolCallId: 'r' } })
  s.message('成功'); s.end(); await h.tick(1500)
  assert.equal(h.results().length, 1)
  assert.doesNotMatch(JSON.stringify(h.sent), /SECRET|base64/)
})

for (const ptc of [false, true]) test(`${ptc ? 'PTC' : '传统'}提问只发一次、清屏，待回答时其他工具或会话不能盖掉提问`, async t => {
  const h = mount(t), s = h.session()
  s.text('旧的正文')
  const ask = { name: 'ask_user_question', arguments: { questions: [{ question: '继续吗？' }] } }
  if (ptc) { ask.subCallId = 'ask'; ask.parentCallId = 'r' }
  else { ask.callId = 'ask'; ask.arguments = JSON.stringify(ask.arguments) }
  for (let i = 0; i < 2; i++) s.event(ptc ? 'tool/ptc-dispatch-start' : 'tool/call', ask)
  await h.tick(200)
  assert.deepEqual(h.by('task/ask').map(x => x.text), ['继续吗？'])
  assert.equal(h.lines().at(-1).kind, 'clear')
  const other = h.session('other')
  other.text('不能顶掉'); s.event('tool/call', { name: 'read', callId: 'a' })
  await h.tick(2100)
  assert.equal(h.by('task/running').length, 0)
  s.event('tool/result', { message: { toolCallId: 'a' } })
  s.event(ptc ? 'tool/ptc-dispatch' : 'tool/result', ptc ? { subCallId: 'ask' } : { message: { toolCallId: 'ask' } })
  s.message('已回答'); s.end(); await h.tick(2000)
  assert.deepEqual(h.results().map(r => r.text), ['已回答'])
})

test('审批只展示一个可操作请求，按实际 outcome 报告，短回复等冷却后仍可完成', async t => {
  const h = mount(t), s = h.session()
  for (const [id, label] of [['rejected', '已拒绝'], ['cancelled', '已取消'], ['unavailable', '不可用'], ['unknown', '未确认'], ['allowed-once', '已通过']]) {
    s.event('approval/asked', { id, toolName: 'bash' })
    const actual = await h.emit('approval/request', { agent: s.agent, toolName: 'bash' }, async () => { await flush(); return id })
    assert.equal(actual, id === 'unknown' ? 'unavailable' : id)
    s.event('approval/decided', { id, outcome: id }); s.event('approval/decided', { id, outcome: 'allowed-once' })
    await h.tick(1)
    assert.ok(h.by('task/running').at(-1).text.includes(label))
  }
  assert.equal(h.by('task/confirm').length, 5)
  assert.equal(h.by('task/confirm/cancel').length, 5)
  s.message('审批后短回复'); s.end(); await h.tick(2000)
  assert.equal(h.results().length, 0)
  await h.tick(6000)
  assert.deepEqual(h.results().map(r => r.text), ['审批后短回复'])
})

test('单个手机决定不可被同时等待的第二个审批消费；取消释放轮询', async t => {
  const h = mount(t), s = h.session(), b = h.session('b')
  const pending = () => new Promise(() => {})
  const req = h.emit('approval/request', { agent: s.agent }, pending)
  assert.equal(await h.emit('approval/request', { agent: b.agent }, async () => 'rejected'), 'rejected')
  files.set('/root/.dsh/.approval_decision', 'allowed-once'); await h.tick(100)
  assert.equal(await req, 'allowed-once')
  const ctrl = new AbortController()
  const abort = h.emit('approval/request', { agent: s.agent, signal: ctrl.signal }, pending)
  await h.tick(1)
  ctrl.abort(); assert.equal(await abort, 'cancelled')
  assert.equal(JSON.parse(files.get('/root/.dsh/.approval_status.json')).active, false)
  assert.equal(h.by('task/confirm').length, 2)
})

test('两个相同短后缀会话独立，子代理不发完成，等待活跃子代理结束', async t => {
  const h = mount(t), a = h.session('A-12345678'), b = h.session('B-12345678')
  const sub = h.session('child', { parentSession: a.agent.id })
  a.message('甲'); b.message('乙'); a.end(); b.end(); await h.tick(2000)
  assert.deepEqual(h.results().map(x => x.text), ['乙'])
  sub.message('不能当作主回答'); sub.end(); await h.tick(1500)
  assert.deepEqual(h.results().map(x => x.text), ['乙', '甲'])
  assert.deepEqual(new Set(h.lines().map(x => x.session)), new Set(['A-12345678', 'B-12345678', 'child']))
})

test('队列、后续轮次、未结束的内层调用和审批均可阻止误报', async t => {
  const h = mount(t), s = h.session()
  for (const setup of [
    () => { s.agent.inbox = { nextTurn: [{}], nextStep: [] } },
    () => { s.agent.inbox = { nextTurn: [], nextStep: [{}] } },
    () => { s.projection.inbox = { 'next-turn': [{}] } },
    () => { s.projection.inbox = { queues: { 'next-step': [{}] } } },
    () => { s.agent.status = 'running' },
    () => s.start(),
  ]) {
    s.start(); s.text('排队中'); s.end(); setup(); await h.tick(1700)
    assert.equal(h.results().length, 0)
    delete s.projection.inbox; delete s.agent.inbox; s.agent.status = 'idle'
  }
  s.start(); s.event('approval/asked', { id: 'a' }); s.message('审批中'); s.end(); await h.tick(2000)
  s.start(); s.event('tool/ptc-dispatch-start', { subCallId: 'a', name: 'read' }); s.message('处理中'); s.end(); await h.tick(2000)
  assert.equal(h.results().length, 0)
  s.start(); s.text('最终答案'); s.end(); await h.tick(1500)
  assert.deepEqual(h.results().map(x => x.text), ['最终答案'])
})

test('goal 仅按 armed + 未耗尽预算留出 8s 续跑观察窗口，未续跑则补发完成且不误报失败', async t => {
  const h = mount(t), s = h.session()
  // 1) 只有持久投影 active（拿不到 activation）：不吞通知
  s.projection.goal = { current: { goal: { phase: 'active' } } }
  s.start(); s.text('投影放行'); s.end(); await h.tick(1600)
  assert.deepEqual(h.results().map(x => x.text), ['投影放行'])
  delete s.projection.goal

  // 2) disarmed 或预算耗尽：1.5s 正常放行
  s.setGoal({ phase: 'active', activation: 'disarmed', roundsStarted: 0, maxGoalRounds: 5 })
  s.start(); s.text('解除武装'); s.end(); await h.tick(1600)
  assert.deepEqual(h.results().map(x => x.text), ['投影放行', '解除武装'])

  s.setGoal({ phase: 'active', activation: 'armed', roundsStarted: 5, maxGoalRounds: 5 })
  s.start(); s.text('预算耗尽'); s.end(); await h.tick(1600)
  assert.deepEqual(h.results().map(x => x.text), ['投影放行', '解除武装', '预算耗尽'])

  // 3) armed 且 8s 内自动起了下一轮：取消完成通知不误报；新一轮失败照常报失败
  s.setGoal({ phase: 'active', activation: 'armed', roundsStarted: 0, maxGoalRounds: 5 })
  s.start(); s.text('准备续跑'); s.end(); await h.tick(3000)
  assert.equal(h.results().length, 3)
  s.start(); s.end('error', { code: 'OVERLOADED', status: 503 }); await h.tick(100)
  assert.equal(h.results().length, 4)
  assert.match(h.results().at(-1).title, /失败/)

  // 4) armed 但 8s 内未自动续跑：到期补发完成，避免一直卡在调用工具
  s.start(); s.text('实际已结束'); s.end(); await h.tick(3000)
  assert.equal(h.results().length, 4)
  await h.tick(5100)
  assert.equal(h.results().length, 5)
  assert.equal(h.results().at(-1).text, '实际已结束')
  assert.equal(h.results().at(-1).title, '任务已完成')
})

test('重试不误报，agent/error 与 turn/end 去重；失败淡出不覆盖下一轮', async t => {
  const h = mount(t), s = h.session()
  const failure = { code: 'OVERLOADED', status: 503 }
  s.text('上次的内容'); s.event('assistant/attempt', { stream: [{ chunk: { type: 'finish', reason: { kind: 'error', failure } } }] })
  await h.tick(2000); assert.equal(h.results().length, 0)
  s.text('重试成功'); s.end(); await h.tick(1600)
  assert.equal(h.results()[0].text, '重试成功')
  s.start(); h.emit('agent/error', { agent: s.agent, turn: 2, error: failure }); s.end('error', failure)
  await h.tick(100); assert.match(h.lines().at(-1).text, /503/)
  s.start(); s.text('新轮'); await h.tick(3600)
  assert.equal(h.lines().at(-1).text, '新轮')
  assert.equal(h.results().length, 2)
  s.end('aborted'); await h.tick(1500)
  assert.match(h.results().at(-1).title, /终止/)
  assert.equal(h.results().length, 3)
})

test('Web 已先作出决定时，不能再弹过期卡或撤回无关卡片', async t => {
  let release
  const h = mount(t, r => r.path === '/app/task/running' ? new Promise(resolve => { release = resolve }) : 'OK')
  const s = h.session()
  await flush()
  s.event('approval/asked', { id: 'fast' })
  assert.equal(await h.emit('approval/request', { agent: s.agent }, async () => 'rejected'), 'rejected')
  s.event('approval/decided', { id: 'fast', outcome: 'rejected' })
  release('OK'); await flush()
  assert.equal(h.by('task/confirm').length + h.by('task/confirm/cancel').length, 0)
})

test('紧急停止只消费一次，保留队列，不重复发 APK 的终止卡', async t => {
  const h = mount(t), s = h.session()
  const calls = []
  s.agent.cancel = (...args) => { calls.push(args); s.end('aborted') }
  files.set('/root/.dsh/.cancel_requested', '')
  await h.tick(3000); await h.tick(3000)
  assert.deepEqual(calls, [[{ kind: 'user' }, { keepInbox: true }]])
  assert.equal(h.results().length, 0)
})

test('未收到持久终态时补报失败，agent 释放后取消所有滞后事件', async t => {
  const h = mount(t), s = h.session()
  h.emit('agent/error', { agent: s.agent, turn: 1, error: { status: 429 } })
  await h.tick(1500)
  assert.match(h.results()[0].text, /429/)
  s.start(); s.message('等待停稳'); s.end()
  h.emit('agent/disposed', { agent: s.agent }); await h.tick(5000)
  assert.equal(h.results().length, 1)
})

test('冷却、思考过滤、isReady 与旧枚举兼容，卸载不再发定时消息', async t => {
  const h = mount(t, r => r.kind === 'reasoning' ? 'SKIP_REASONING' : 'OK'), s = h.session()
  const think = () => s.event('assistant/chunk', { chunk: { type: 'reasoning-delta', text: '思考' } })
  think(); await h.tick(150); think(); await h.tick(150)
  assert.equal(h.lines().length, 1)
  await h.tick(8000)
  assert.equal(h.by('plugins')[0].loaded, 'active,legacy')
  assert.match(h.by('plugins')[0].failed, /failed:3/)
  await h.tick(60000); think(); await h.tick(150); assert.equal(h.lines().length, 2)
  s.text('未结束'); s.end(); h.dispose(); await h.tick(0)
  const count = h.sent.length
  await h.tick(10000)
  assert.equal(h.sent.length, count)
  assert.equal(h.results().length, 0)
})
