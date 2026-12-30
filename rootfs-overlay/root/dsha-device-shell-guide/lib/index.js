/** DSHA 设备能力引导：使用 DSH 的消息工厂与已提交事件判重。 */
import { createRequire } from 'node:module';

// 消除 LD_PRELOAD 环境变量泄漏至子进程与宿主 Android nsenter 命令
if (process.env.LD_PRELOAD) {
  delete process.env.LD_PRELOAD;
}
export const name = 'dsh-device-shell-guide';

// 常驻层只概括 phone 的实际能力；工具和子操作在对应技能中展开。
const PROMPT = [
  '【DSHA Native】Android Root容器(uid=0)，中文。phone MCP 仅具备下列功能，按用户实际需求调用：',
  'dsha-phone：查可启动应用、打开应用/链接、查联系人、查询和发送短信、管理日历、按文件名查授权共享媒体索引及分享URI、读写剪贴板、发通知、拨号、闹钟、计时器、分享、打开地图地点/指定设置页、查通话账户/SIM和请求状态。',
  'dsha-ui：仅在用户要观察屏幕或操作App界面时读屏/截图、采集列表、点击/长按、输入、滚动、按系统键；handoff 仅用于用户要求接管或登录、验证码、支付等本人操作。',
  '设备、导出与共享存储按需挂载另用 dsha-device（仅此用3095桥）。容器默认仅挂载 /sdcard/Download/DSHA，需读写手机其他共享目录时再按需申请挂载 /mnt/手机存储（单次10分钟）。无技能目录按需读 /root/dsha-device-shell-guide/skills/<名>/SKILL.md；缺定义时若有 mcp__phone__load_tools，按原名加载再调。拒绝或不可用须说明，禁止用 HTTP、/exec、ADB 或 Root 绕过。',
  '授权明确且信息齐全按APK策略直调，勿重复授权。写请求按要求用唯一request_id；dispatched仅提交，verified=false不等于失败。原ID查状态，不重发、不换通道重做、不读屏验证。',
  'PTC 按需加载后，下一模型步骤再调用新工具。有状态动作顺序执行，用 inspect 展示图像或必要字段，不打印 Base64。仅长时间 handoff 且上限允许时给 run_code 设置 timeoutMs: 720000，普通调用不延长。',
  '本机禁止杀死 DSH（3080）或原生桥（3095），勿用 killall node 等广泛杀进程命令。禁止全盘遍历 /、/sdcard 或 /mnt/手机存储，禁止写入/擦除/格式化 /dev/block、改 SELinux 或刷机。重启须用户授权；危险命令、容器内 nsenter 宿主操作、共享存储挂载三类审批相互独立，触发确认后等待授权，不重复执行，禁止绕过 POLICY_BLOCKED。',
].join('\n');

function approvalTitle(value) {
  if (typeof value !== 'string') return '';
  const text = value.replace(/[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]/g, '')
    .replace(/[\s\u0000-\u001f\u007f-\u009f]+/g, ' ').trim();
  const chars = Array.from(text);
  return chars.length > 200 ? chars.slice(0, 200).join('') + '…' : text;
}

export function apply(ctx) {
  // Resolve per execution so parallel conversations and descendants never share a global source.
  ctx.inject(['shellEnv', 'subagents', 'sessionProjections'], sourceCtx => {
    sourceCtx.shellEnv.register({
      name: 'dsha-command-approval-source',
      variables: {
        DSH_APPROVAL_ROOT_SESSION_ID: { description: 'Main conversation ID for command approval routing.' },
        DSH_APPROVAL_CONVERSATION_TITLE: { description: 'Main conversation title for command approval display.' },
        DSH_APPROVAL_AGENT_TITLE: { description: 'Subagent task title for command approval display.' },
      },
      resolve({ agent }) {
        if (!agent) return {};
        try {
          const root = sourceCtx.subagents.rootOf(agent);
          const title = sourceCtx.sessionProjections.stateOf(root.session, 'title');
          const child = root !== agent;
          // A fork can inherit its parent's chat title; use the child's own task descriptor.
          const identity = child ? sourceCtx.sessionProjections.stateOf(agent.session, 'subagent').identity : undefined;
          return {
            DSH_APPROVAL_ROOT_SESSION_ID: root.session.header.id,
            DSH_APPROVAL_CONVERSATION_TITLE: approvalTitle(title) || '未命名对话',
            DSH_APPROVAL_AGENT_TITLE: child
              ? approvalTitle(identity && agent.session.isOwnSeq(identity.seq) ? identity.label : '') || '未命名子代理'
              : '',
          };
        } catch {
          // Missing runtime ownership must not misattribute a child command to itself.
          return {};
        }
      },
    });
  });
  let systemActive = false;
  const guided = new WeakSet();
  const inspected = new WeakSet();
  const isGuide = event => event?.type === 'user/message'
    && event.data?.source?.kind === 'plugin' && event.data.source.plugin === name;
  // 作用域注入不会阻塞极简配置的启动；标准配置只走系统提示，避免双份引导。
  ctx.inject(['systemPrompt'], promptCtx => {
    promptCtx.systemPrompt.section({ name: 'dsh:device-shell-guide', order: 150, text: PROMPT });
    promptCtx.effect(() => { systemActive = true; return () => { systemActive = false; }; });
  });
  ctx.on('session/event', (session, event) => { if (isGuide(event)) guided.add(session); });
  ctx.on('agent/pre-step', async ({ agent, step, signal }, next) => {
    const decision = await next();
    if (systemActive || decision.kind !== 'enter' || signal?.aborted || step !== 1) return decision;
    const session = agent?.session;
    if (!session || !Array.isArray(decision.messages) || decision.messages.length === 0) return decision;
    if (!inspected.has(session)) {
      inspected.add(session);
      // 恢复/分叉的历史也参与判重；不修改已有 V3 事件或消息身份。
      if (session.snapshotEvents?.().some(isGuide)) guided.add(session);
    }
    if (guided.has(session)) return decision;
    // 仅备用引导需要消息工厂，使用启动脚本通过 NODE_PATH 提供的 DSH 依赖。
    const { createUserMessage } = createRequire(import.meta.url)('@deepseek-ai/dsh-llm');
    const guide = createUserMessage({
      content: [{ type: 'text', text: PROMPT }],
      source: { kind: 'plugin', plugin: name, form: 'snapshot', sections: [{ name, text: PROMPT }] },
    });
    // 后续插件仍可能拒绝步骤，因此仅在 session/event 确认写入后标记已注入。
    return { ...decision, messages: [guide, ...decision.messages] };
  }, { prepend: true });
}
