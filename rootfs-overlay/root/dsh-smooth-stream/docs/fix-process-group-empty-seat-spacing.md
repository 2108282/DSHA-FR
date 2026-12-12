# rebuild.26–28 重要修复：空队列留白、增量空态与前台恢复

本文集中记录 `0.11.0-rebuild.26` 至 `rebuild.28` 阶段的修复、实现演变与验证边界，供后续排障、重构和升级 DSH 时核对。对应版本记录见 [rebuild.26 变更](changes-0.11.0-rebuild.26.md) 与 [rebuild.28 变更](changes-0.11.0-rebuild.28.md)。

## 26–28 的演变与发布状态

| 阶段 | 修改内容 | 状态与继承关系 |
|---|---|---|
| rebuild.26 | 补齐过程分组内部的空 slot、保留空 Markdown 与空原子渲染器间距过滤；保留有效内容及原生交互 | 已提交的修复基线，关键问题和约束见下文 |
| rebuild.27 候选阶段 | 将复杂 CSS 祖先结构推导改为每成员增量空态标记，补充属性变化、局部更新及生命周期回归；与原有前台唤醒恢复整合 | 本地构建与安装验证阶段，未作为独立 Git 发布版本提交；其完整工作纳入 rebuild.28，不能当作另一个已发布版本 |
| rebuild.28 | 在 `test` 整合前台唤醒恢复与增量空态优化，保留 rebuild.26 的布局语义，补齐加载更早历史后的首个有效行间距 | 已提交并推送 `origin/test`；完整验证为 25 个文件、592 项测试，未执行 npm 发布 |

本阶段始终保留两条独立路径：布局修复处理空队列节点的间距；前台恢复处理浏览器暂停后丢失的播放帧和管线发布。不能用其中一条替代另一条。

## 问题表现与影响

会话开启逐字播放时，后续工具或消息可能已经进入原生过程分组，但仍在等待前文播放及协议结束边界。这些节点尚无可见内容，却可能继续贡献成员间距，使最后可见内容与运行状态之间出现不断增大的空白。

这是过程分组内部的布局问题。即使顶层会话 Flow 已过滤空节点，分组自己的 flex 列仍会单独计算成员间距。仅修顶层规则会漏掉这一层。

## 根因：slot 为空，外层 Seat 不为空

以下是与问题有关的原生节点层级示意，省略了无关属性：

```html
<div data-step-process-content data-chat-flow>
  <div data-chat-node-key="visible" data-chat-flow-key="visible">
    <div data-slot="conversation.chat.node">已经显示的内容</div>
  </div>
  <div data-chat-node-key="queued" data-chat-flow-key="queued">
    <div data-slot="conversation.chat.node"></div>
  </div>
</div>
```

播放器尚未准入节点时，渲染器返回 `null`，内部 `conversation.chat.node` slot 可以匹配 `:empty`；但外层 Seat 仍包含这个 slot，不能匹配 `:empty`。原生过程分组按外层 Seat 的 `:not(:empty)` 筛选相邻成员，因此把这些排队节点也算进了间距。

使用实际官方 `ChatGroupSeat`、`ChatNodeSeat` 和发布的 CSS 进行回归时，32 个等待播放的空 slot 对应的 Seat 均匹配原生 4px 上边距规则，即可累积 **32 × 4px = 128 CSS 像素**的额外上边距。这是结构、选择器与级联规则证据，不是实体 WebView 的像素测量结果，也不代表所有会话固定多出 128px。

## rebuild.26 的修复原则

在启用播放器的会话 Flow 内，单独重算过程分组的有效成员间距：

- 排除内部 slot 为空的排队节点，以及保留实例但实际渲染为空的 Markdown 和原子渲染器外壳。
- 空节点不贡献成员间距；两个有效内容成员之间继续使用原生 `--dsh-chat-flow-gap` 变量及其默认值。
- 覆盖规则必须高于原生分组间距规则的优先级，不能依赖样式加载先后。
- 保留 Seat、slot、keyed 渲染器实例、ref 和折叠交互。节点获准显示后，在原实例上恢复有效成员间距。
- 图片、代码、思考展开内容及停止标记即使没有普通正文文字，也不能被误判为空。
- 关闭平滑输出后退出插件覆盖范围，交回原生布局。

这项修复不调整吐字时间上限、滚动弹簧或预留空间，也不改变工具的后端并行执行。

## rebuild.27–28：增量空态标记与布局修复保留

`rebuild.26` 通过 CSS 结构选择器识别上述空节点。`rebuild.28` 保留其布局语义，用 [布局状态控制器](../src/client/playbackLayoutState.ts) 缓存每个成员的结构空态，仅在状态变化时更新属性，减少插件 CSS 对复杂祖先 `:has(...)` 推导的依赖。

当前实现由三部分配合：

| 位置 | 职责 |
|---|---|
| [sessionPlaybackReact.tsx](../src/client/sessionPlaybackReact.tsx) | 在启用播放器的真实 Flow 上安装布局观察器，生命周期结束时清理 |
| [playbackLayoutState.ts](../src/client/playbackLayoutState.ts) | 标记分组及成员的空/非空状态，识别保留的空外壳，移除或禁用时恢复标记 |
| [SessionPlaybackAssistant.module.css](../src/client/SessionPlaybackAssistant.module.css) | 将分组成员上边距重置，再仅对有效内容成员应用原生间距变量 |

当前分组使用 `data-smooth-layout-group` 标记，成员使用 `data-smooth-layout-item="empty"` 或 `"content"` 标记。空态判断依据实际结构；不能改成 `textContent.trim()`，否则可能误伤图片、代码及其他非文字内容。

控制器只在空/非空等依赖状态变化时写入标记。普通深层正文字符追加不重判历史列表；直接 Text 的空串切换、slot、steering 与投影 class 的原位变化由窄观察补足。新增子树仍检查其内部过程分组，移除成员通过祖先索引清理，禁用、卸载、StrictMode 和 Suspense 恢复均需保持标记及观察器生命周期正确。

顶层 Flow 与过程分组继续分别控制间距。加载更早历史控件之后，即使首个有效内容前仍有保留空壳，也必须保留有效行自己的原生首行间距；不能靠统一清零所有 margin 达成空白消除。

## rebuild.28：前台唤醒恢复

浏览器或 Android WebView 后台暂停时，可能保留 `requestAnimationFrame` 的数字句柄，却不再交付对应回调。单凭“已有帧句柄就不再排帧”的保护条件，会把播放时钟或管线发布永久误判为仍在等待。

- [SessionPlayback.wake()](../src/client/sessionPlayback.ts) 取消旧帧、重置计时时钟并重新排帧；帧令牌使取消后晚到的旧回调失效。
- [React 连接层](../src/client/sessionPlaybackReact.tsx) 监听原生前台事件 `dsha:foreground`、`pageshow`、`focus` 和页面重新可见的 `visibilitychange`，唤醒相应会话播放时钟，并在卸载时移除监听。
- [快速发布管线](../src/client/conversationPipeline.ts) 在同类唤醒事件到达时，刷新仍被截留的待发布内容；释放最后一个安装租约时清理监听和包装。

这不是后台持续运行保证，不增加恢复批次，也不强制滚动到最新位置。仍需保留用户上翻阅读时的滚动让出策略及原有吐字、弹簧和预留参数。

## 必须保留的回归

[原生注入测试](../tests/session-playback-injection.client.spec.tsx) 包含以下两项关键用例：

1. `does not accumulate sibling margins on queued seats inside the shipped process group`：一个可见但尚未结束的头节点，加 32 个排队工具节点。确认 slot 为空而 Seat 不为空；原生规则计入 32 个间距，插件规则将其上边距归零。放行后，第二个 Seat 保持同一 DOM 实例并恢复有效成员间距。
2. `ignores retained empty Markdown in group spacing while preserving images, code and stopped content`：空 Markdown 不贡献间距，图片、代码和停止标记仍显示；关闭插件后标记清理，原生间距恢复，原节点实例保留。

可从仓库根目录定向执行：

```sh
node node_modules/vitest/vitest.mjs run tests/session-playback-injection.client.spec.tsx tests/playback-layout-state.client.spec.tsx tests/session-playback.client.spec.tsx tests/conversation-pipeline.client.spec.tsx --reporter=dot --maxWorkers=2
```

[空态单测](../tests/playback-layout-state.client.spec.tsx) 补充局部更新、直接 Text 与属性依赖、重复标记写入及移除清理；[播放时钟测试](../tests/session-playback.client.spec.tsx) 与 [管线测试](../tests/conversation-pipeline.client.spec.tsx) 验证丢失帧后的恢复路径。原生注入回归还覆盖禁用恢复、StrictMode 和 Suspense 生命周期。

升级宿主或重构布局时，必须同时检查顶层 Flow 和过程分组内部两层，复核实际 DOM 层级、选择器优先级、内容准入和禁用恢复。不要通过删除排队节点或统一清空所有间距来绕开回归。

## 验证记录与边界

- `rebuild.26` 当时的记录：类型检查、24 个文件共 577 项测试、构建与差异检查通过，其中分组与渲染注入测试共 128 项通过；独立源码和 UI/UX 审查未发现剩余阻断。
- `rebuild.28` 整合后的记录：类型检查、25 个文件共 592 项测试、构建与差异检查通过。完整说明见 [rebuild.28 变更](changes-0.11.0-rebuild.28.md)。
- 自动化回归验证原生结构、选择器匹配、级联优先级和生命周期，不提供实体 WebView 像素布局或帧率证据。不能据此声称录屏中的全部空白都已消失。

真实界面验收应观察：排队期间空白不随空 Seat 数量增长；内容入场后间距正常；图片、代码、停止标记和折叠操作保留；关闭插件恢复原生行为。若空白位于运行状态之后，还需另查宿主输入区避让、安全区或折叠占位。
