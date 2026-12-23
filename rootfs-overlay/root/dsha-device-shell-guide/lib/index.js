/** DSHA 设备能力引导：使用 DSH 的消息工厂与已提交事件判重。 */
import { createRequire } from 'node:module';

// 消除 LD_PRELOAD 环境变量泄漏至子进程与宿主 Android nsenter 命令
if (process.env.LD_PRELOAD) {
  delete process.env.LD_PRELOAD;
}
export const name = 'dsh-device-shell-guide';

// 只常驻环境、路由和不能依赖技能命中的约束。详细流程由 DSH 的文件技能提供。
const PROMPT = [
  '【DSHA Native】Android Root 容器（uid=0），中文交流。开发诊断用容器工具；网页 DOM、存储和插件记录不用读屏。提到 APK、页面或工具失败不构成读屏理由；已有截图用图像工具。',
  '手机业务与 App 只用 mcp__phone__*。按需加载：原生业务 dsha-phone，界面 dsha-ui，设备与导出 dsha-device（仅此类用 3095 桥）。旧版无目录时按需读 /root/dsha-device-shell-guide/skills/<技能名>/SKILL.md。缺工具且有 mcp__phone__load_tools 时按目录原名加载，下一步调用。不可用或被拒绝就说明，禁止用 HTTP、/exec、ADB 或 Root 绕过。',
  '明确授权且信息齐全时按 APK 确认策略直接用原生接口，不重复授权。写请求按要求传唯一 request_id；dispatched 只表示已提交，verified=false 不等于失败。需查状态用原 ID，不重发、不换通道重做。仅应要求或确需界面时用 screen，不能验证原生结果。mcp__phone__handoff 仅限用户要求接管或登录、验证码、支付等本人操作。',
  '本机禁止杀死 DSH（3080）或原生桥（3095），勿用 killall node 等广泛杀进程命令。禁止全盘遍历 / 或 /sdcard、写入/擦除/格式化 /dev/block、改 SELinux 或刷机。重启须用户授权；破坏性命令触发确认后等待授权，不重复执行；禁止绕过 POLICY_BLOCKED。',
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
