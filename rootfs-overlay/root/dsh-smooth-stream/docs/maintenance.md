# 开发与维护指南

适用版本：正式版 `0.12.0`。日常开关与调参见 [主说明](../README.md)，模块职责和完整源码树见 [架构指南](architecture.md)。

## 源码与安装包的区别

Git 仓库用于开发，包含源码、测试、基准、诊断脚本、旧复现台架和文档。安装包由 [package.json 的 files 白名单](../package.json) 决定，主要携带编译后的 `lib`、插件源码、安装 patch 和选定 Markdown 文档；不会自动包含完整测试与脚本目录。

- 运行入口使用构建产物，Host 为 `lib/index.js`，Client 为 `lib/client.js`。只改 `src` 不会更新已安装插件。
- `pnpm build` 只编译，不打包、不安装、不推送、不发布 npm。
- `pnpm pack` 单独生成版本压缩包。目录安装与压缩包安装均应先确认构建完成。
- 本地工作区、profile 已安装目录和浏览器当前已加载脚本是三份不同状态。判断升级要核对目标 profile、管理器应用结果和页面版本。
- 对于 npm 安装，设置卡的更新动作遵守 profile 的依赖范围；它不保证跨版本范围升级。开发目录安装使用本地构建与重新安装流程。

## 两类配置怎么区分

### Host 启动配置

[安装 patch](../cordis.patch.yml) 为插件条目提供启动配置；[Host schema](../src/plugin.ts) 校验后，通过 [启动桥](../src/boot-config.ts) 供浏览器入口读取。它不是设置页的实时编辑通道。改动后需要让目标配置重新加载，再按管理器要求刷新页面。

| 字段 | 默认 | 合法值 / 范围 | 当前运行时意义 |
|---|---|---|---|
| `preset` | `balanced` | `realtime` / `balanced` / `silky` | 当前会话路径取基础速率 120 / 110 / 64 字/秒，再叠加生效调参、积压和跟随背压；不是固定最终速度 |
| `mode` | `typewriter` | `typewriter` / `teleprompter` | 兼容旧配置；两值使用同一套当前引擎 |
| `revealCharsPerSec` | 80 | 5–200 | 仅保留校验与兼容传递，当前不控制吐字速度 |
| `scrollSpeedPxPerSec` | 48 | 1–200 | 兼容字段，当前不控制跟随速度 |
| `maxScrollSpeedPxPerSec` | 1000 | 1–2000 | 兼容字段，当前不控制最大滚动速度 |

[预设定义](../src/client/streamPresets.ts) 仍保留其他历史参数字段，不能把整个表都解释成当前会话路径的效果。当前主会话只从该表使用 `defaultCps`；[旧流式 hook](../src/client/useSmoothStreamContent.ts) 另有自己的预设表。

### 用户实时设置

[共享设置](../src/settings.ts) 定义默认值；设置卡通过插件设置通道读写，Host 保存在 `${DSH_HOME}/storages/smooth-stream-settings.json`，未设置 `DSH_HOME` 时以 `/root/.dsh` 为基目录。正常使用优先通过设置卡保存，不把用户偏好写进安装 patch。

- 未保存编辑在当前页面试用，保存才持久化；放弃修改回退至保存值。
- HUD 的 `debugEnabled` 与自定义参数的 `debugTuningEnabled` 独立。
- “恢复默认参数”实际选择调试默认值，不是生产默认值；两套参数见 [主说明](../README.md#调参怎么生效)。
- 旧配置缺少 `debugTuningEnabled` 时，会按旧 `debugEnabled` 迁移以保留原有效状态。
- 已移除的 `backgroundRecovery`、`foregroundRecoveryDelayMs`、`logarithmicFade` 字段被忽略，不会恢复旧功能。
- 单帧微步长的面板范围与 Host 接口校验统一为 1–300 整数；生产默认仍为 4，调试默认仍为 16，扩展上限不会自动修改已保存值。

## 改什么功能，先找哪里

| 变更目标 | 实现位置 | 优先验证 |
|---|---|---|
| 协议顺序、块身份与结束边界 | [streamOrder](../src/client/streamOrder.ts)、[sessionPlaybackReact](../src/client/sessionPlaybackReact.tsx) | [协议顺序测试](../tests/stream-order.client.spec.tsx)、[注入测试](../tests/session-playback-injection.client.spec.tsx) |
| 共享字符预算、帧上限、队列推进 | [sessionPlayback](../src/client/sessionPlayback.ts) | [会话播放测试](../tests/session-playback.client.spec.tsx) |
| 已有前缀、历史与实时内容识别 | [entryBaseline](../src/client/entryBaseline.ts) | [基线测试](../tests/entry-baseline.client.spec.tsx)、[注入测试](../tests/session-playback-injection.client.spec.tsx) |
| 卡片可见文字、隐藏内容、展开快照 | [usePlaybackDomText](../src/client/usePlaybackDomText.ts) | [DOM 文字测试](../tests/playback-dom-text.client.spec.tsx) |
| 思考摘要、展开正文与手动接管 | [reasoningPlayback](../src/client/reasoningPlayback.ts)、[sessionPlaybackReact](../src/client/sessionPlaybackReact.tsx) | [思考测试](../tests/reasoning-playback.client.spec.tsx)、[播放控制测试](../tests/playback-controls.client.spec.tsx) |
| 原生插槽包装与卸载恢复 | [rendererAdapter](../src/client/rendererAdapter.ts)、[flowPresentationAdapter](../src/client/flowPresentationAdapter.tsx) | [渲染适配测试](../tests/renderer-adapter.client.spec.tsx)、[注入测试](../tests/session-playback-injection.client.spec.tsx) |
| 滚动、预留空间、样式所有权与清理 | [FollowHost](../src/client/FollowHost.tsx)、[teleprompterGlide](../src/client/teleprompterGlide.ts) | [预留预算测试](../tests/runway-budget.client.spec.tsx)、[原生跟随测试](../tests/follow-native.client.spec.tsx)、[位移表面测试](../tests/shift-surfaces.client.spec.tsx) |
| 空 slot 或分组队列留白 | [布局状态](../src/client/playbackLayoutState.ts)、[布局 CSS](../src/client/SessionPlaybackAssistant.module.css)、[投影层](../src/client/sessionPlaybackReact.tsx) | [空态测试](../tests/playback-layout-state.client.spec.tsx)、[注入测试](../tests/session-playback-injection.client.spec.tsx)，再检查真实 WebView 几何 |
| 快速发布管线 | [conversationPipeline](../src/client/conversationPipeline.ts) | [管线测试](../tests/conversation-pipeline.client.spec.tsx) |
| 新设置、默认值与保存校验 | [settings](../src/settings.ts)、[Host 实现](../src/plugin.ts)、[API 契约](../src/settings-api.ts)、[浏览器 API](../src/client/smooth-stream-settings-api.ts)、[设置控制器](../src/client/smooth-stream-card-controller.ts) | [Host 设置测试](../tests/settings.host.spec.tsx)、[实时设置测试](../tests/runtime-settings.client.spec.tsx)、[设置卡测试](../tests/settings-card.client.spec.tsx) |
| HUD 参数控件、指标与诊断 | [DebugPanel](../src/client/DebugPanel.tsx)、[debugRuntime](../src/client/debugRuntime.ts)、[文案](../src/client/locales.ts) | [面板测试](../tests/debug-panel.client.spec.tsx)、[设置卡测试](../tests/settings-card.client.spec.tsx) |

部分测试仍保留历史上的 recovery 名称；文件名不表示对应恢复机制仍存在。应按测试当前断言判断行为。

## 常用命令

先使用 [包清单](../package.json) 要求的 Node.js 与 pnpm 版本，命令从仓库根目录执行。

```sh
pnpm install
pnpm typecheck
pnpm test --reporter=dot
pnpm build
git diff --check
```

定向验证示例：

```sh
pnpm exec vitest run tests/session-playback-injection.client.spec.tsx --reporter=dot
pnpm exec vitest run tests/session-playback.client.spec.tsx tests/entry-baseline.client.spec.tsx --reporter=dot
```

| 命令 | 用途与边界 |
|---|---|
| `pnpm build` | 生成 Host ESM 和浏览器 Client bundle；构建会校验 Client 边界 |
| `pnpm dev:watch` | 持续重建插件产物；不等于安装目录或页面自动更新 |
| `pnpm host:sync` | 构建并核对产物；不执行安装 |
| `pnpm benchmark` | 运行仓库的流式 hook 基准；不等于实际 WebView 的共享队列观感验证 |
| `pnpm build:repro` | 编译已有独立台架；台架不模拟完整注入 Flow、协议排序和原生卡片 |
| `pnpm pack` | 根据包白名单生成压缩包；不会发布 npm 或上传 Git |

其他 `probe-*`、`verify-*` 和浏览器审计脚本保留在源码仓库。它们可能依赖特定页面、旧台架或测试会话，应先核对入口和适用范围；不能把脚本存在、能编译或旧结果当成当前实机通过。

生产插件通过 Cordis 注入宿主服务，`@deepseek-ai/*` 契约优先用 `import type`，不要为了取运行时符号静态导入另一份宿主实现。跟随和显示适配应保留原生 keyed 实例、ref、交互与卸载恢复。

## 验证分层

1. 类型检查与构建：验证接口、依赖和分发入口。
2. Vitest：验证协议、队列、设置、React 生命周期和 DOM 结构/选择器；布局数据通常受控，不代表实际像素观感。
3. 独立审查：检查作用范围、边界和用户操作流程。
4. 安装到目标 profile 后的真实页面：确认版本、设置、console/插槽错误、滚动几何和录屏表现；这一步需要真实已连接界面或受支持的诊断通道。

正式版的验证与边界见 [0.12.0 变更](changes-0.12.0.md)，此前专项检查结果见 [rebuild.30 变更](changes-0.11.0-rebuild.30.md)。不要用另起模拟页面、旧动图或 jsdom 截图替代目标 WebView。

## 诊断和维护边界

- 若空白位于最后可见内容与运行状态之间，先检查沿途未准入节点的高度、margin、分组内间距；若在运行状态之后，再检查宿主折叠占位和输入区避让。不要只凭“底部有空白”就改吐字时间参数。
- `maxFrameDeltaMs` 作用于文字预算，跟随运动仍独立采用 32ms 长帧限幅；二者不控制同一件事。
- 诊断录制存在当前浏览器内存，刷新或卸载会丢失。停止时先取出并清理录制，再尝试写剪贴板；复制失败需修正权限后重新录制，不能保证再点停止就能重取原记录。
- 设置 RPC 失败不等于保存成功；应依据设置卡错误与重试反馈。版本显示也应结合服务是否就绪及实际安装来源核对。
- 正文封口后重新开流不一定是重试；同 generation 且文本不变或只追加时保留已显示前缀，generation 改变或非前缀重新开流仍重置。复现测试不能代替原始事件证据，不能仅凭新摘要出现就认定上游提前封口。
- 读取文件摘要可能是没有 `data-path-label` 的原生按钮。按已验证的 read ToolRow/header 结构区分标题、摘要与操作，不要把全部按钮放进文字队列，也不要跳过全部可点击摘要。
- 不把源码树中的旧 helper 文件、历史文案或旧配置字段当成当前功能入口；先沿 [客户端入口](../src/client/index.ts) 的实际引用检查。

## 提交与发版流程

1. 在 [包清单](../package.json) 更新版本，新增对应变更说明，并更新中英文主说明的当前版入口。同一个待发布候选版内的修复与文档整理可共用版号，不因每次编辑再加一次版本。
2. 新增需要随包分发的文档时，同时加入 `files` 白名单。新设置需同步默认值、Host schema、两端 API、控制器、UI 和兼容测试。
3. 执行类型检查、全量测试、构建和差异检查。检查生成 bundle 的差异，不手动修补生成代码。
4. 审查最终 diff，将源码、测试、必要生成产物和文档一起提交。使用清晰的 Conventional Commit，例如 `fix: remove queued process group spacing`。
5. 推送到明确的分支。Git 提交、推送、npm 发布、profile 安装与页面刷新是不同动作，分别确认状态。
6. 安装验证后记录真实版本、配置及观察结果，再把“尚未实机验证”改成已验证结论。

本轮工作在 `test` 分支继续，包含原有前台唤醒恢复及空态标记优化；分支代码不自动代表当前 profile 已安装版本。
