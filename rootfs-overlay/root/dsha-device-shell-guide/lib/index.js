/** DSHA 设备能力引导：使用 DSH 的消息工厂与已提交事件判重。 */
import { createRequire } from 'node:module';
import { createHmac } from 'node:crypto';
import { closeSync, fstatSync, readFileSync } from 'node:fs';

// DSHA-ORIGIN-1. The launcher opens the private key outside rootfs. Never put it
// in a command line, the guest filesystem, or the environment inherited by tools.
// This checks routing metadata, not the integrity of the entire UID 0 runtime.
function takeOriginKey() {
  if (process.env.DSHA_ORIGIN_FD !== '9') return;
  delete process.env.DSHA_ORIGIN_FD;
  try {
    const file = fstatSync(9);
    if (!file.isFile() || file.size !== 64 || (file.mode & 0o077)) return;
    try {
      const key = readFileSync(9, 'ascii');
      if (/^[0-9a-f]{64}$/.test(key)) return key;
    } finally { closeSync(9); }
  } catch { /* The APK rejects unsigned privileged requests. */ }
}
const originKey = takeOriginKey();

// 消除 LD_PRELOAD 环境变量泄漏至子进程
if (process.env.LD_PRELOAD) {
  delete process.env.LD_PRELOAD;
}
export const name = 'dsh-device-shell-guide';

// 常驻层仅保留容器环境、工具边界与硬底线；具体用法按需读取对应技能分片。
const PROMPT = [
  '【DSHA Native】中文 Android 端 Agent。',
  '1. 默认处于 Android chroot 容器内（uid=0），容器默认挂载 /sdcard/Download/DSHA。访问容器外其他手机共享目录时，按需通过 dsha-device（3095 桥 / dsha-storage）申请挂载 /mnt/手机存储；挂载后直接用文件工具读写。',
  '2. 若有 mcp__phone__load_tools：phone MCP 是基础操控手机服务工具，并非 Linux 代码项目工具；仅具备 dsha-phone、dsha-ui 两个技能对应的功能，按用户实际需求调用，其他功能本 MCP 不具备。',
  '3. 禁止杀死 DSH（3080）或原生桥（3095）服务进程，勿用 killall node 等广泛杀进程命令。禁止全盘遍历 /、/sdcard 或 /mnt/手机存储，禁止写入/擦除/格式化 /dev/block、改 SELinux 或刷机。重启须用户授权。',
  '4. 容器内享有高权限，但危险命令、宿主操作与容器外共享存储挂载存在审批。触发审批或拦截后等待授权确认并说明，不重复执行、不换通道绕过，禁止绕过 POLICY_BLOCKED。',
  '5. 如果理解不清楚，具体看 /root/dsha-device-shell-guide/skills/<名>/SKILL.md（含 dsha-phone、dsha-ui、dsha-device）。',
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
        DSH_APPROVAL_PROOF: { description: 'Launch-scoped origin proof for the approval client; do not display.' },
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
          const rootId = root.session.header.id;
          const sessionId = agent.session.header.id;
          const conversation = approvalTitle(title) || '未命名对话';
          const task = child
            ? approvalTitle(identity && agent.session.isOwnSeq(identity.seq) ? identity.label : '') || '未命名子代理'
            : '';
          const proof = originKey ? createHmac('sha256', originKey)
            .update(['DSHA-ORIGIN-1', rootId, sessionId, conversation, task].join('\0')).digest('base64url') : '';
          return {
            DSH_APPROVAL_ROOT_SESSION_ID: rootId,
            DSH_APPROVAL_CONVERSATION_TITLE: conversation,
            DSH_APPROVAL_AGENT_TITLE: task,
            DSH_APPROVAL_PROOF: proof,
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
