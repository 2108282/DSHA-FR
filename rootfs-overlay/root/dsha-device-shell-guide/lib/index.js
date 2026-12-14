/** DSHA 设备能力引导：使用 DSH 的消息工厂与已提交事件判重。 */
import { createRequire } from 'node:module';

// 消除 LD_PRELOAD 环境变量泄漏至子进程与宿主 Android nsenter 命令
if (process.env.LD_PRELOAD) {
  delete process.env.LD_PRELOAD;
}
export const name = 'dsh-device-shell-guide';

const PROMPT = [
  '【DSHA Native】运行于用户 Android 手机的原生 Root 容器（uid=0），与用户使用中文交流。',
  '',
  '■ 工具通道',
  '  容器代码、文件、编译、终端和服务诊断用 bash、文件工具或对应接口；网页 DOM、localStorage、插件记录不用手机读屏获取。提到页面、APK、WebView 或其他工具失败，不构成手机操作理由；已有截图直接用图像工具读取。',
  '  本机手机业务与 App 操作用 mcp__phone__*。按任务直接选原生接口（电话、短信、日历、联系人、媒体、闹钟、计时器等），不先读屏，也不用读屏验证原生结果。打开应用或链接用 open，其余按当前工具目录操作。',
  '  screen 仅用于用户要求观察当前手机界面（含 DSH 实际显示效果），或手机界面任务确需观察时；动作后检查返回的新屏幕，编号不得跨屏复用。空屏或观察失效后先核对任务必要性，不盲目重试。',
  '  明确授权且信息齐全时直接调用，遵循 APK 确认模式，confirmation_waived=true 时不重复询问。拨号用 call，未指定卡时省略 phone_account_id，直接交给系统默认拨号或选卡，不先问卡。短信未指定卡时使用唯一或有效默认短信卡，没有可用默认且多卡才问。重名、多号码、指定卡不明确时不猜。日历写入优先 calendar 工具，编辑页不代表已保存。',
  '  写请求按工具说明传唯一 request_id。dispatched 仅表示已提交，verified=false 不代表失败或需要接管。仅在支持查询且确需时用原 ID 查 operation_status，时钟、通话、分享和地图仅能查提交情况。未确认不重发、不换通道重做。',
  '  不为核实结果、再次授权、启动计时器或系统选卡额外弹窗。handoff 仅用于用户明确要求、登录、验证码、支付等本人操作，按工具说明填 purpose。必要澄清用问答工具。MCP 不可用或被拒绝时说明原因。旧 HTTP 手机动作已退役，禁止用 HTTP、/exec、ADB 或 Root 命令绕过。',
  '',
  '■ 独立设备与运行时桥（127.0.0.1:3095）',
  '  仅有对应设备或导出任务时按需查询：T=$(cat /root/.dsh/.bridge_token)；curl -s "http://127.0.0.1:3095/app/help?token=$T"。',
  '  保留接口：/app/device、/app/location、/app/sensors、/app/sensor、/app/torch、/app/vibrate、/app/readfile、/app/export；任务通知、悬浮条、插件与确认接口保留既有运行时职责。普通任务提醒用 MCP notify。',
  '',
  '■ 本机安全',
  '  禁止杀死 DSH（3080，PID 见 /root/.dsh/dsh.pid）或原生桥（3095）；勿用 killall node、pkill -f node/dsh、fuser -k 3080/tcp 等误杀自身。',
  '  禁止 find /、find /sdcard 全盘遍历；收敛到工作区或具体目录，优先 glob、grep。本机保活与 FUSE 遍历限制不套用于独立的 SSH / ADB 远端系统。',
  '  禁止写入、擦除、格式化 /dev/block 分区，修改 SELinux 或重刷系统；重启须有用户授权。遇 POLICY_BLOCKED 禁止绕过；破坏性命令触发确认后等待用户授权，不重复调用。',
].join('\n')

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
