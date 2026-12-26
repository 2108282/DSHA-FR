# 架构与源码导航

本文面向正式版 `0.12.0`，依据当前 [package.json](../package.json)、[Host 入口](../src/index.ts) 和 [浏览器入口](../src/client/index.ts) 的实际源码整理。先说明功能如何连接，再提供文件地图。这里描述的是代码行为与验证范围，不是设备帧率或视觉效果的保证。

## 1. 这个插件负责什么

插件在 DSH 原有会话界面上增加一层**显示进度**：模型和工具照常产生数据，原生 Conversation 照常组装消息；插件决定本会话新内容何时进入界面、当前显示多少文字，以及是否接管底部跟随滚动。

三个概念应分开看：

| 概念 | 由谁负责 | 插件的作用 |
| --- | --- | --- |
| 实际执行进度 | DSH 后端、模型、工具与 Session | 不改变工具调度，也不让并行工具改为串行执行 |
| 消息内容与原生交互 | DSH Conversation、Chat Flow、各节点渲染器 | 借用官方数据与组件，保留 Markdown、工具卡、折叠、搜索和操作入口 |
| 可见内容的播放进度 | 本插件的 SessionPlayback | 对本次进入会话之后收到的新内容排序、逐步显示；可选地协调滚动 |

例如，后端可能已经启动第二个工具，前端仍在显示前一段正文。这是显示队列尚未追上实际执行进度，不意味着后端停在前一个工具。当前工具卡在执行期间仍可更新；后继卡片等待该工具结果和已显示卡片的可见文字排空，避免参数或结果摘要晚到时越过展示顺序。

## 2. 仓库地图

| 路径 | 用途与维护边界 |
| --- | --- |
| [src/](../src/) | 手工维护的 TypeScript、React、CSS Modules 与类型声明；运行逻辑的主要依据 |
| [lib/](../lib/) | `pnpm build` 生成的 Host 库和浏览器包。修改源码后构建生成，不应在此直接修功能 |
| [repro/](../repro/) | 独立浏览器台架、假数据与 shims。目前主要接的是旧 `useSmoothStreamContent` hook，不等同于当前 SessionPlayback 注入链路；其中 bundle 为生成物 |
| [scripts/](../scripts/) | 构建新鲜度检查、基准启动、DOM 热路径计数及各种浏览器/Host 探针。部分脚本属于早期台架，运行前须查看目标、参数与副作用 |
| [benchmarks/](../benchmarks/) | 旧流式 hook 的计算函数基准与诊断 shim；不能用它的结果推断整个当前会话渲染管线的帧率 |
| [tests/](../tests/) | Host 与浏览器单元/集成回归。包含当前 SessionPlayback、原生 slot 注入、事件基线、DOM 文本、滚动，以及仍保留的旧 hook 测试 |
| [docs/](./) | 本文、版本变更、静态介绍/安装站点和媒体。较早说明可能描述过去的实现，应对照当前入口与引用关系阅读 |
| `artifacts/`、`dist/`（本地生成，可不存在） | 本地验证产物、打包产物等；不是手工实现入口，也不是正在运行哪个版本的充分证据 |
| `node_modules/`（安装依赖后生成） | 依赖与开发期使用的 DSH 契约，不是本插件源码或 Git 仓库应提交的内容 |

几个顶层文件决定“源码如何被加载”：

- [package.json](../package.json)：版本、导出、依赖、构建命令、DSH bundle/client 元数据与发布文件白名单。包根导出指向 `lib/index.js`，`./client` 指向 `lib/client.js`。
- [cordis.patch.yml](../cordis.patch.yml)：bundle 装配时插入 Host 插件及其配置默认值。
- [smooth-stream-off.yml](../smooth-stream-off.yml)：单独保留的关闭覆盖文件，使用前应检查它与当前 profile 的装配关系。
- [tsdown.config.ts](../tsdown.config.ts)：分别构建 Node ESM Host 库与浏览器模块包；处理 CSS Modules 内联及跨插件值导入检查。
- [tsconfig.json](../tsconfig.json)、[tsconfig.paths.json](../tsconfig.paths.json)、[vitest.config.ts](../vitest.config.ts)：类型检查、开发期路径解析和测试环境。
- [pnpm-lock.yaml](../pnpm-lock.yaml)、[pnpm-workspace.yaml](../pnpm-workspace.yaml)：锁定依赖与工作区配置。
- [AGENTS.md](../AGENTS.md)：仓库维护规范。Node 与 DSH 版本范围以当前 `package.json` 为准，不应只依赖旧文字说明。

### 完整 src 文件树与职责

以下列出当前 `src/` 中全部文件；“兼容/台架”表示其真实引用范围，不表示可以直接删除。

```text
src/
├── index.ts                           Host 公共入口，重导出 apply/name/Config
├── plugin.ts                          Host schema、设置读写、boot 注入与 RPC 生命周期
├── config.ts                          Host 装配配置契约、默认值和 boot global 名
├── boot-config.ts                     向 index HTML 写入已校验的装配配置
├── settings.ts                        用户偏好、生产参数与调参默认值
├── settings-api.ts                    两端共用的 RPC 端点名和返回类型
├── settings-channel.ts                RPC 首选注册与经过 admission 的兼容路由
├── profile-installation.ts            安装来源识别与固定 npm 更新操作
├── package-meta.ts                    Host 从包清单读取名称、版本
├── css-modules.d.ts                    CSS Modules 的 TypeScript 类型声明
└── client/
    ├── index.ts                       浏览器装配入口：服务、slot、设置与样式绑定
    ├── entryBaseline.ts               Session 进入基线、新旧内容来源与冻结前缀
    ├── streamOrder.ts                 step 级 wire block 顺序、封口和 attempt 元数据
    ├── flowPresentationAdapter.tsx    原位包装官方 Flow，保留 entry 及其子 slot
    ├── rendererAdapter.ts             原位包装 keyed Chat 节点，订阅新注册并可还原
    ├── sessionPlaybackReact.tsx        Flow scope、来源注册、节点投影与 reasoning 交互
    ├── sessionPlayback.ts             无 React 依赖的会话单时钟播放队列
    ├── usePlaybackDomText.ts           原生卡片可见 Text 节点与共享队列之间的桥
    ├── playbackLayoutState.ts          缓存原生 Seat/slot 的结构空态，按状态切换更新间距标记
    ├── reasoningPlayback.ts           signature 过滤、原生思考摘要与预览投影
    ├── streamPresets.ts               当前播放入口使用的 preset 数据
    ├── FollowHost.tsx                 节点与底部跟随 hook 的连接层
    ├── FollowHost.module.css          跟随容器的局部 layout/style containment
    ├── teleprompterGlide.ts            滚动所有权、弹簧、空间补偿、手势与收尾
    ├── SessionPlaybackAssistant.module.css
    │                                  空 Markdown/卡片与顶层、分组间距适配
    ├── conversationPipeline.ts        可探测、实例级的 animation-frame 发布优化
    ├── SmoothStreamCard.tsx           全局设置页卡片及诊断采集入口
    ├── SmoothStreamCard.module.css    设置卡片样式
    ├── smooth-stream-card-controller.ts
    │                                  暂存编辑、读取、保存、取消与更新状态
    ├── smooth-stream-settings-api.ts  浏览器 Connection RPC 适配和返回值解析
    ├── clientStore.ts                 不同内核 store 模块的探测与本地 fallback
    ├── locales.ts                     设置与诊断界面的中英文文案
    ├── DebugPanel.tsx                 会话侧诊断面板、参数控件与数据复制
    ├── DebugPanel.module.css          诊断面板样式
    ├── debugRuntime.ts                共享诊断状态、参数选择与有界采样
    ├── useSmoothStreamContent.ts      旧独立字符串 reveal hook 与纯计算函数
    ├── useFpsGuard.ts                 旧 hook 台架用的帧率/可见性提交保护
    ├── AgentRowEntrance.module.css    保留的旧入场样式；当前源码未检出导入
    └── turn-process-face.d.ts         保留的最小折叠契约；当前源码未检出使用
```

## 3. 两层配置：装配时配置与用户偏好

### Host 装配配置

[config.ts](../src/config.ts) 定义 `StreamConfig`，[plugin.ts](../src/plugin.ts) 用 Schemastery 校验，[boot-config.ts](../src/boot-config.ts) 经 `webServer.tapIndex()` 写入 `__DSH_SMOOTH_STREAM_CONFIG__`。浏览器在 `apply()` 时读取一次；没有 Host bridge 时用共享默认值，有 bridge 但结构错误时抛错。

| 字段 | 当前作用 |
| --- | --- |
| `preset` | 当前会话播放取 `streamPresets.ts` 的 `defaultCps`：realtime 120、balanced 110、silky 64，再叠加队列压力和实际启用的调参 |
| `mode` | 兼容旧覆盖配置。`typewriter` 与 `teleprompter` 当前不选择两套独立运行引擎 |
| `revealCharsPerSec` | 保留 schema/boot 字段以兼容旧配置；当前入口不把它当播放速度 |
| `scrollSpeedPxPerSec`、`maxScrollSpeedPxPerSec` | 同属兼容字段；当前跟随使用弹簧与几何约束，不按这两个值匀速巡航 |

因此，修改旧 YAML 里的速度数字，不一定改变当前显示速度。排查时先确认字段是否进入当前 `SessionPlayback.configure()` 或跟随参数，而不是只看它有没有出现在 schema。

### 可实时调整的用户 settings

[settings.ts](../src/settings.ts) 与 Host `StreamSettingsSchema` 定义用户偏好。它们由插件自己的 RPC 通道 `/smooth-stream` 读取与保存，持久文件位于 **DSH 数据目录**下的 `storages/smooth-stream-settings.json`，不是 Host 装配 YAML。

| 设置 | 当前默认值 | 行为 |
| --- | --- | --- |
| `enabled` | `true` | 是否启用插件显示投影；关闭时立即采用原生完整内容 |
| `controlScroll` | `true` | 是否另外接管底部跟随；关闭后文字播放仍可运行，滚动交还 Host |
| `motionPreference` | `force-smooth` | `auto` 跟随系统 reduced-motion；`force-reduced` 关闭播放投影；`force-smooth` 强制启用 |
| `thinkAutoExpand` | `true` | 插件自动展开仍在播放的思考正文；用户手动操作后尊重该思考块的原生展开状态 |
| `fastFold` | `true` | 只对 Host 已提交为隐藏的过程行施加 `display:none`，不抢先结束原生折叠动画 |
| `fastPipeline` | `true` | 启用可探测的 Conversation `animation-frame` 发布优化 |
| `keepStreamOnToolCall` | `true` | 工具调用到来时保留前面文字的播放；关闭时对工具边界前的文字采用跳过剩余显示债务的策略 |
| `debugEnabled` | `false` | 诊断 HUD/测量开关 |
| `debugTuningEnabled` | `false` | 是否应用已保存的物理参数，与 HUD 开关独立 |
| `debugTuning` | 见源码 | 文字倍率、压力、每帧字数、帧间隔上限、弹簧及 runway 等 |

生产参数与面板“重置”的调参默认值不是同一组。物理调参关闭时使用 `DEFAULT_STREAM_PRODUCTION_TUNING`，打开时使用保存的 tuning；不能用“诊断面板是否显示”判断调参是否生效。

设置界面的连接关系是：

```text
设置卡片 / 诊断面板
  → SmoothStreamCardController（暂存、保存、取消）
  → smooth-stream-settings-api（Connection RPC）
  → plugin.ts（字段校验、内存值、文件保存）

Controller 当前值 → SettingsCell → Flow / 快速折叠 / 发布优化
```

Controller 将暂存值也提供给 `SettingsCell`，所以编辑可以先影响本页显示，保存负责持久化，取消撤销暂存值。设置卡片通过 `settings.section` 注册，诊断入口通过 `conversation.session.header.utilities` 注册；可选的 locale、connection 不齐全时，流式入口仍可使用默认值。

[settings-channel.ts](../src/settings-channel.ts) 优先走 `connection.rpc.handle()`；兼容路径也必须经 `connection.admit()` 才分发请求。缺少 admission 时会失败，不以无认证路由补救。

需要留意当前 fallback 的局限：`SettingsCell` 与 Controller 会读取浏览器已有缓存，但这不是独立的可靠保存通道。RPC 读取失败时，Controller 目前会构造一个回退视图，版本还固定为 `0.11.0-rebuild.2`；之后保存仍调用 RPC。因而不能仅凭卡片可见、显示可写或版本标签，就确认 Host 可达、偏好已落盘或当前加载版本。

## 4. 当前运行链路

```mermaid
flowchart TD
  S[DSH Session 事件窗口] --> B[entryBaseline：历史切面与 live 来源]
  S --> C[原生 Conversation / Chat 组装]
  S --> O[streamOrder：wire index、seq、封口元数据]
  B --> F[SessionPlaybackFlow / PlaybackScope]
  O --> F
  C --> F
  F --> Q[SessionPlayback：同一 Flow scope 的单时钟队列]
  Q --> N[SessionPlaybackNode]
  N --> A[Assistant blocks 显示投影]
  N --> D[原生卡片 + DOM Text 桥]
  A --> R[原生节点 / Markdown / Reasoning 渲染器]
  D --> R
  R --> H[可选 FollowHost / 滚动跟随]
```

图中的两条 Session 分支是配合关系：**内容仍由官方 assembler 组装**；基线和顺序模块只补充来源、身份与边界证据，不另写一套消息解析器。

### 4.1 先判断“这是历史还是本次新来的内容”

[entryBaseline.ts](../src/client/entryBaseline.ts) 借用 `sessions.binding(sessionId)` 的 `session`、`eventSource` 观察面。在进入会话时建立基线，并订阅后续变化：

- 初始窗口、`replace` 或 revision 不连续：保守重建基线，不能证明是新内容的部分按历史处理。
- `prepend`：是翻页加载的旧消息，不重播，也不重置当前 live 尾部。
- 连续的 `append`：在 Session 已 ready、播放启用时记录 live 事件、step 与 block。
- `settle-assistant` / durable message：在官方移除 transient attempt 后保留已经证明的来源身份，使播放进度可延续到最终消息。

“新”不是指 renderer 刚挂载，也不是指消息还标着 `running`。重新进入一个正在输出的会话，已经收到的前缀立即显示，只有之后的新后缀参与播放。关闭功能时，基线将已收到的片段冻结为已见前缀；重新打开不会重播关闭期间的输出。

实现避免在正常进入时急切遍历完整历史文本。只有需要恢复某个尚未识别的活动 attempt 前缀时才按需查找对应历史片段；这不等于“永远不读历史”或“所有操作常数时间”。

### 4.2 顺序来自协议，不来自组件位置猜测

[streamOrder.ts](../src/client/streamOrder.ts) 注册一个 Conversation definition，将元数据放在 step 的 `dsh-smooth-stream/order` 下：

- block 的首次事件 `seq`；
- 原始 wire index 与官方压缩后的 `blocks[]` 下标之间的映射；
- attempt 身份、retry/reset revision；
- 显式 `block-end` 与 durable settlement 的封口证据。

wire index 可能稀疏，不能直接当作 `node.data.blocks` 下标。`alignStreamOrder()` 会先与完整 block 数组对齐，再按 reasoning/response 分区选取。中断结算若改变了 block 形状，不能仅凭文字相似就沿用旧映射。

### 4.3 Flow 管范围，Node 管显示

[flowPresentationAdapter.tsx](../src/client/flowPresentationAdapter.tsx) 原位包装 `conversation.chat.flow` 的组件，而不是再注册一套聊天 UI。它保留原有 entry、options 和子 slot 所属关系，并监听后续 slot 注册。

[sessionPlaybackReact.tsx](../src/client/sessionPlaybackReact.tsx) 中：

- `SessionPlaybackFlow` 结合 enabled、motion preference 与系统 reduced-motion 判断投影是否启用。
- `PlaybackScope` 持有基线、一个 `SessionPlayback`、来源身份、分组/折叠标志与工具边界。
- scope 以 sessionId 为生命周期边界；同会话 builder 替换不应当作新会话，离开会话后再进入则建立新的进入切面。
- 只有 live 来源进入播放账本。已结算历史直接用原生节点，静态分组也尽量跳过额外来源观察。
- 原生 group selector、group action 与 disclosure 仍负责真正的数据、折叠和定位；插件只观察或在尚未获准入场时暂缓返回可见分组。
- 生命周期清理区分暂时的 Suspense 隐藏与真正离开，避免短暂隐藏就销毁整条播放进度。

[rendererAdapter.ts](../src/client/rendererAdapter.ts) 负责原位包装 keyed `conversation.chat.node`。当前入口明确纳入 `assistant-step`、`tool-call`、`context`、`command`、`system-prompt`、`model-retry`、`turn-tail`；`user`、`steering`、`command-input`、`turn-process` 等不由这组装饰器接管。

回合尾部 `turn-tail` 与正文位于同一 Flow，包含“已编辑”文件汇总、交付文件及原生回合操作。其 `data.seq` 是真实 `turn/end` 事件，用于基线来源判断；`anchorSeq` 带宿主合成偏移，只用于呈现排序。尾部作为原子来源等待前文排空与封口，准入后复用原生组件及交互；已准入的实时尾部在设置切换时保留组件实例，历史尾部仍直接显示。

没有 Flow playback context 时，节点包装器直接回到原组件；它不会在当前入口里自动启动旧字符串 hook。卸载时，两个 adapter 都仅在 entry 仍是自己包装的版本时还原它，避免覆盖别的插件之后的更改。

### 4.4 SessionPlayback 才是当前文字时钟

[sessionPlayback.ts](../src/client/sessionPlayback.ts) 管的是 `PlaybackSegment`，每段包含 `id`、排序 tuple、完整文本、是否封口、是否隐藏、generation 和已见前缀等信息。

主要规则如下：

1. 一个 Flow scope 中所有受管来源共享队列和 rAF 时钟；正常排序以协议 `seq` 为首，再加视觉位置等辅助顺序。
2. 当前段字已显示完，但协议尚未封口时，仍是屏障。网络暂时没新字不等于 block 已完成，不能据此提前放行后面的工具卡或回复。
3. 非文本卡片还可带 `awaitPresentation`，入场后须收到可见呈现确认才释放屏障。没有可用的测量/受控滚动入口时会及时释放，不等待不存在的动画回调。
4. 同源追加保留已显示前缀，包括同一 generation 的段从 sealed 回到未封口且文本不变或只追加的情况；generation/attempt 改变或非前缀重新开流仍重置。前序重新打开时，已显示的后继可暂时收回入场许可，但保留消费进度，之后整体恢复而非再打一次字。
5. 文字以 Unicode code point 计数，并处理 chunk 切断代理对的边界；这仍不是完整 grapheme cluster 分词，不能泛称每个用户感知字形都不可拆分。
6. 每帧预算受 preset、backlog 压力、`maxRevealCps`、`cadenceClamp`、`maxFrameDeltaMs` 和共享 reveal scale 约束；它不使用旧 hook 的整套 EMA 算法。
7. 订阅按脏 source ID 分发，追加尽量走局部更新；队列顺序变化、替换、删除等仍可能需要重排或扫描。

工具卡按同一协议位置注册入场段（`order` 末项 `0`）和结束段（末项 `2`）；原生组件的可见 Text 节点位于两者之间（末项 `1`）。入场确认只放行本卡文字，结束段等待 `tool-result`，或宿主明确关闭步骤/回合、隐藏该节点；隐藏分组也释放结束段。这样准备中只有标题、暂时没有摘要的卡片不会提前放行后继，无摘要的卡片也遵守顺序。来源选择只额外观察结束状态变化，普通参数/内容更新仍由原生组件与 DOM 桥处理，避免每个字符重注册整张卡片。

账本会清理可回收的旧状态，但仍活动的来源不因达到一个固定数量就强行丢弃，所以“有保留上限”不等于所有场景的总内存硬封顶。

### 4.5 两种内容接法都复用原生渲染器

**Assistant：先投影数据，再给原生组件。** `SessionPlaybackAssistant` 将尚未入场的 block 投影为空文本占位，将已入场的 text/reasoning 变为当前显示前缀。原生 Markdown、图片、代码、停止标记和 reasoning 组件继续工作。尚未获准入场且没有既有可见内容的 Assistant 返回 `null`，让原生节点 slot 真正保持空。

这层投影在还有本地文字待播放时，可能把传给该原生 Assistant 组件的 `data.status` 暂时显示为 `running`，让其展示符合播放进度；它不修改 Session 原始状态，也不修改后端执行状态。

**工具/命令/上下文等卡片：先用原生组件，再连接可见 Text 节点。** [usePlaybackDomText.ts](../src/client/usePlaybackDomText.ts) 观察原组件的文本和局部结构变化，将符合条件的可见文本注册到同一 SessionPlayback，再写回当前可见前缀。DOM 元素、链接和原生卡片仍由原组件持有。

这个桥不是对整张卡片的所有文字无差别打字：按钮、工具栏、菜单、无障碍状态、输入控件、隐藏内容等有排除与保护规则；原生 disclosure 的内容摘要和引用等则有明确的内容判断。展开工具详情也不能被当成一条全新的后端流重新播放。`MutationObserver` 会区分桥自身写入与原组件变更，追加优先局部处理，结构变化则保守重新检查相关区域。

读取卡片的可打开文件摘要是一个可能没有 `data-path-label` 的按钮。桥通过 read ToolRow 根标记和原生 header 中标题后直接兄弟按钮的结构识别此摘要，让其可见文字加入队列；标题、带无障碍标签的操作按钮、菜单触发器及工具栏仍由原生显示，隐藏文件输出不消耗字符预算。识别不依赖本地化标题或 CSS 哈希；升级官方组件后需复核这些结构契约。

## 5. reasoning：摘要、正文和用户手动展开

[reasoningPlayback.ts](../src/client/reasoningPlayback.ts) 与 React 连接层共同处理思考块：

- 开头的 `<signature>…</signature>` 元数据不进入可见正文。只有 signature、没有可见思考文字时，不应生成一个抢先占位的思考行。
- 折叠预览遵循原生 ReasoningRow 的段落摘要规则。运行中换到新段落时，摘要作为新的显示 generation 更新；完成后恢复原生的完成态首行摘要规则。
- 自动展开开启时，正文也在共享队列里按节奏显示。自动展开是单向操作，播放结束不会强制把它折回去。
- 用户手动展开、关闭或切换后，该 block 交回原生/manual 所有权，正文采用原生可见文本，剩余隐藏播放不应继续阻塞后续回复。两个内容相同的思考块也有各自的身份，不能因文本相同就共享展开权。
- Body Slot 同时保留原始 `rawText` 与去掉 signature 的显示 `text`，不靠更换整个思考组件来实现动画。

因此，关闭自动展开不意味着禁用原生思考组件，也不意味着用户不能手动查看完整思考正文。

## 6. 可选滚动跟随的责任边界

[FollowHost.tsx](../src/client/FollowHost.tsx) 将节点连接到 [teleprompterGlide.ts](../src/client/teleprompterGlide.ts) 的 `useConversationFollow()`：Assistant 通过锚点解析原生根元素，不在原生 Markdown 外再套一个布局盒；其他卡片使用局部 follow host。

跟随引擎围绕原生 `[data-conversation-scroll]` 工作，结合内容提交、ResizeObserver、滚动 floor、弹簧积分、临时变换与 runway/底部空间补偿。它会测量运行状态和 composer 的几何边界，协调新内容与固定界面之间的安全显示空间；也有向上滚轮/触摸意图释放、返回底部后重新跟随、所有权交接与完成收尾等处理。

这些能力的边界是：

- `controlScroll=false` 时不接管 scrollport；当前文字播放链路仍成立。
- “测量状态栏和 composer”不等于接管它们的业务内容。运行状态、倒计时、composer Todo 等仍属于 Host，不加入文字串行队列。
- 某些 CSS 选择器会明确排除 `[data-chat-running]` 等原生状态节点，避免消息间距修复改掉它们的特有间距。
- `runwayPx=0` 仅关闭插件额外预测空间，不消除 Host 自己的折叠 spacer、输入框净空或 safe-area。
- 引擎有布局测量与样式/滚动写入，也使用临时 transform。不能由此宣称“零 layout”“始终只在 GPU 执行”或“任何设备永不抖动”。

当前 SessionPlayback 连接层传入 `predictive:false`；底层仍保留 predictive 与空间收尾能力。诊断面板里出现某个旋钮，不意味着每一种调用方式都会使用它的全部分支。

## 7. 为什么空 slot 和 CSS 适配很重要

原生 Flow 对空行的判断与 React 组件是否“没有可见文字”不是同一回事。一个保留了实例的空 Markdown 外壳、或一个里面只有空 slot 的 Seat，都可能不是 CSS 的 `:empty`，继而被原生兄弟选择器计算出额外 margin。

[布局状态控制器](../src/client/playbackLayoutState.ts)、[SessionPlaybackAssistant.module.css](../src/client/SessionPlaybackAssistant.module.css) 与连接层分工如下：

1. **真正未入场**：Assistant 返回 `null`，使 `conversation.chat.node` slot 本身保持空。
2. **实例已挂载但 Markdown 渲染为空**：只隐藏实际 `div:empty` 包装，并把识别出的空 Assistant/atomic 行高度、最小高度和上下 margin 归零。图片、代码、disclosure、停止标记即使没有普通 `textContent`，也不能被当作空白删除。
3. **顶层 Flow**：连接层在真实 Flow 上绑定布局控制器，以 `data-smooth-layout-item` 缓存节点是否参与间距，以 `data-smooth-empty` 识别两类保留空壳。仅在结构空态变化时写回标记，CSS 不再用祖先 `:has(...)` 反复推导内部 Markdown 结构；沿用 `--dsh-chat-flow-gap`，保留加载更早历史控件后的首行间距。
4. **相邻行特殊间距**：空 response/command/context/retry 不应让下一行误继承 response/process 等分支的额外间距，同时保留后继行自己的原生策略。
5. **过程分组内部**：分组内容有自己的 flex 列，顶层规则不会自动覆盖它。当前规则在本播放 Flow 内，对 `[data-step-process-content]` 的有效成员重新计算 sibling margin，避免大量排队 Seat 每个叠加一段空白，把 running 状态越推越远。
6. **DSH 0.4.0-alpha.2**：尊重行上的 `data-chat-empty`，标记存在时不跟踪该行内部的空态依赖，移除时重新读取当前内容。追加批次标记同时识别行本身和旧版直接气泡。Flow 共用一个结构观察器，以白名单追踪这两个原生属性及 `data-slot`，只为需要跟踪 class 或直接文本的行建立额外观察。插件不会写入原生标记。

布局控制器的浅层判定有意依赖当前原生 DOM 标记和结构，不能用 `textContent.trim()` 判断空态。初次扫描 Flow 后，新增分组只在新增子树内发现；移除通过已跟踪的祖先索引清理，浅层结构按受影响的行去重重判。普通深层正文的字符追加不触发布局观察器；直接文本节点由空变非空等会影响 `:empty` 的边界，及 slot、steering、投影 class 的原位变化由窄观察补足。新增非空子树仍需检查其中是否有分组，这不等于每次扫描既有历史。禁用或卸载时清理插件标记，并保留原生节点与样式。升级 DSH 后若结构改变，应复核真实 slot/Seat/Markdown 层级及回归测试，不能只继续提高 CSS 优先级。此优化减少的是插件的结构推导依赖，不代表已测得真实 WebView 帧率收益。

## 8. 辅助优化与兼容代码的真实用途

### 发布优化不是新消息协议

[conversationPipeline.ts](../src/client/conversationPipeline.ts) 只在发现兼容的 binding 形状后包装实例的 `publish()`。启用 `enabled && fastPipeline` 且发布类型为 `animation-frame` 时，用受控的一帧调用 `flush()`；其他发布保留原方法。不改原型，不改 Session 原始事件，不承诺对未知内核结构都有效。卸载会还原自己装的包装，并把未完成发布交还原路径。

`fastFold` 的样式则由浏览器入口单独控制，只让已经同时带隐藏标记和 `[hidden]` 的过程内容退出布局，并对已完成区域施加有限 containment；这不是新的折叠状态机。

### 不要把“文件仍存在”与“当前入口在使用”混为一谈

| 模块 | 当前引用核对结果 | 维护时应怎样理解 |
| --- | --- | --- |
| [rendererAdapter.ts](../src/client/rendererAdapter.ts) | 直接由当前 `client/index.ts` 安装 | 当前主链路，不能笼统叫“旧 rendererAdapter 路径已废弃” |
| [useSmoothStreamContent.ts](../src/client/useSmoothStreamContent.ts) | 当前浏览器入口未导入；`repro/`、`benchmarks/stream-engine.ts` 与旧 hook 回归测试仍导入 | 保留的独立字符串引擎和计算台架。它的 EMA、恢复与 drain 规则不能套到当前 SessionPlayback 上 |
| [useFpsGuard.ts](../src/client/useFpsGuard.ts) | 独立 repro 台架引用；当前主入口未接入 | “掉帧且离屏时暂停 hook 提交”是该台架能力，不能当作当前所有节点播放的全局承诺 |
| [streamPresets.ts](../src/client/streamPresets.ts) | 当前 React 播放与 Flow adapter 引用 | 当前 preset 源；旧 hook 内还保留一份同形数据，两者不应靠想当然推断同步 |
| [clientStore.ts](../src/client/clientStore.ts) | 设置 Controller 与 debugRuntime 引用 | store 模块位置的运行时兼容，不代表插件承诺支持其注释提到的所有旧内核；兼容范围仍看包清单 |
| [entryBaseline.ts](../src/client/entryBaseline.ts) 的 fallback helper | 保留 `getFallbackEntryBaseline()`，当前主入口走 Flow baseline | 不能仅看到 helper 就声称无 Flow 时会自动回放 |
| [AgentRowEntrance.module.css](../src/client/AgentRowEntrance.module.css)、[turn-process-face.d.ts](../src/client/turn-process-face.d.ts) | 当前仓库 TS/TSX/MJS 引用搜索未检出消费方 | 保留文件，说明范围即可；删除需另行核对外部源码导入与兼容约束 |

## 9. 从哪里排查，以及验证能证明什么

| 症状/改动目标 | 优先阅读 |
| --- | --- |
| 进入会话就重播历史、开关后重播、翻页影响 live 尾部 | [entryBaseline.ts](../src/client/entryBaseline.ts)、[entry-baseline 测试](../tests/entry-baseline.client.spec.tsx) |
| 工具卡提前出现、文本被后继越过、retry 继承旧进度 | [streamOrder.ts](../src/client/streamOrder.ts)、[sessionPlayback.ts](../src/client/sessionPlayback.ts)、[队列测试](../tests/session-playback.client.spec.tsx) |
| 原生 slot、分组、思考或空白占位异常 | [sessionPlaybackReact.tsx](../src/client/sessionPlaybackReact.tsx)、[注入回归](../tests/session-playback-injection.client.spec.tsx) |
| 卡片文字消失、展开详情重播、可见文本更新失序 | [DOM 文本桥](../src/client/usePlaybackDomText.ts)、[对应测试](../tests/playback-dom-text.client.spec.tsx) |
| 滚动抢夺、回弹、输入框附近净空异常 | [teleprompterGlide.ts](../src/client/teleprompterGlide.ts)、[runway 测试](../tests/runway-budget.client.spec.tsx)、[跟随边界测试](../tests/follow-resume-boundaries.client.spec.tsx) |
| 设置无法读取、保存失败、显示错误版本 | [Host plugin](../src/plugin.ts)、[RPC channel](../src/settings-channel.ts)、[Controller](../src/client/smooth-stream-card-controller.ts) |
| 设置切换不影响性能优化或卸载后异常 | [conversationPipeline.ts](../src/client/conversationPipeline.ts)、[对应测试](../tests/conversation-pipeline.client.spec.tsx) |

常规开发检查命令见 [package.json](../package.json)：`pnpm typecheck`、`pnpm test`、`pnpm build`。构建会更新 `lib/`，不要把仅跑类型检查当成浏览器包已更新。

[scripts/check-card-hotpath.mjs](../scripts/check-card-hotpath.mjs) 是当前 DOM 桥/播放引擎的有界 jsdom 操作计数比较，关注遍历、排序和 Unicode 完整解码等调用次数；它不是设备耗时或帧率测试。[benchmarks/stream-engine.ts](../benchmarks/stream-engine.ts) 则导入旧 hook 的计算函数，测量对象不同。

诊断功能在 [debugRuntime.ts](../src/client/debugRuntime.ts) 中集中管理，显式采集时可以记录 block 投影状态、row/flow 几何、rAF 间隔和可用的 long-task 信息；样本有界，block/layout 记录不包含回复原文。指标是否有值还取决于当前路径是否有对应报告者，不能把某项为空解释为“没有发生问题”。

本文编写时核对了源码入口、模块引用、当前 CSS 选择器与回归测试覆盖点，**没有启动浏览器、运行实机视觉验证或重新测量帧率**。jsdom 的结构、选择器与模拟时钟测试能够验证状态和若干边界，但不能证明 Android WebView 中的实际排版、合成、触摸反馈与长会话平滑度；这些仍须在目标 DSH 版本和真实设备上复核。
