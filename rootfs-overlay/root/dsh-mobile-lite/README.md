# DSH Mobile Lite (移动端轻量极简复用插件)

## 1.0.16 更新

修复手机端输入框内部「+、权限、上传」按钮挤压重叠：左侧工具组及权限容器不再先被压窄，使宿主能按完整控件宽度判断是否折叠模型文字。上传按钮保留独立的 28×28 占位，不隐藏按钮或改变文件选择流程；输入框外的统计行、普通控件行单排及子代理双主键换行规则均保持不变。

新增 `npm run test:composer-layout` 检查按钮占位与发布产物样式同步。这是静态布局契约检查，不等于 Android 实机视觉验证。更新插件后刷新页面加载新样式，无需重启后端或应用宿主补丁。

## 1.0.15 更新

插件自带 TypeScript 6.0.3 的宿主端解析库，支持离线安装，无需全局 TypeScript。仅在开启输入法保护时按需加载，插件启动、打开设置、查询状态和关闭已记录的保护均无需加载。解析库缺失或校验失败时，设置页会提示重新安装插件，侧栏手势、正文宽度、统计和上传入口可继续使用。

使用 1.0.14 的现有部署记录可直接查看状态或关闭保护。仅有更早的手动备份时，在设置中点击“重试生效”验证和迁移旧记录。详见[补丁与依赖说明](patches/README.md)。

## 1.0.14 更新

在现有「设置 → Mobile Lite」增加“启用输入法保护”开关，保留原有历史会话/菜单焦点处理逻辑。打开开关后备份并注入；关闭时仅在目标和备份哈希仍匹配的情况下恢复原始文件。操作后请刷新页面。正文宽度控制保留在同页，开关状态读取当前 DSH 安装的实际文件，不保存在浏览器中。

已去掉自动注入钩子：安装、启动、模块图更新及打开设置页均不应用补丁。只有显式操作开关才执行，DSH 更新覆盖补丁后需重新打开开关。宿主路径来自当前 `profileContext.installAnchor` 和客户端 bundle 注册；不依赖固定版本字符串，只接受三个目标均唯一且符合预期的 AST 结构。写入采用同目录临时文件校验后原子替换，中途失败回滚前序目标；通过 `clientModules.rebuilt` 更新当前 Host 的资源缓存。状态与操作接口均要求认证。手动回退命令仍保留。结构与接口回归测试不等于 Android 输入法实机验证。

## 1.0.12 更新

左侧栏抽屉打开时，将官方遮罩的底色变为透明并去掉背景模糊；保留遮罩命中区域及官方 `toggleSidebar()` 点击收起逻辑。仅覆盖 `[data-sidebar-drawer] > [data-sidebar-mask]`，不影响其他弹窗遮罩。

样式独立维护于 `src/client/styles/sidebar-mask.ts`，由客户端入口统一注入和清理。本次不需要运行宿主补丁脚本；升级插件并刷新页面后生效。

## 1.0.11 更新

手机打开历史会话时，恢复草稿和模型光标位置，但不随编辑器挂载自动弹出输入法。修复作用于移动插件启用且匹配 `(max-width: 1023px) and (pointer: coarse)` 的场景：绑定 Session 编辑器时暂时阻止 Lexical 同步 DOM 选区，并移除常驻输入节点继承的焦点；随后立即恢复编辑能力，用户点击输入框仍可正常输入。桌面端和插件停用时保持宿主行为。

沿用下方命令菜单补丁的应用入口，统一管理两个源码文件和一个宿主浏览器产物，保留 1.0.10 的“+”按钮修复。仅支持 **DSH 0.2.3-alpha.3**。升级已有部署时先用旧脚本回退并归档备份，再生成新部署记录；详见 [补丁说明](patches/README.md#历史会话编辑器焦点补丁1011)。

## 1.0.10 更新

针对 **DSH 0.2.3-alpha.3** 的命令菜单焦点补丁：移动插件启用且匹配 `(max-width: 1023px) and (pointer: coarse)` 时，按下输入框的“+”先保存草稿插入范围，再将焦点转移到按钮，避免编辑器残留焦点在键盘手动收起后再次唤起输入法；已打开的软键盘也会随焦点转移收起。选中项仍通过宿主原有流程写入草稿。键盘/辅助技术激活、桌面端及未启用插件时保持原有导航行为。直接点击输入框仍可输入。

这是显式应用的宿主前端补丁，不是仅安装插件即可生效的 CSS 改动。使用 `npm run patch:command-menu` 生成候选，`npm run test:command-menu` 检查，`npm run patch:command-menu:apply` 备份并部署；随后重新加载插件并刷新页面。版本不符或目标已有其他改动时拒绝覆盖。旧版补丁须先用旧脚本回退并归档部署记录；原始备份不可覆盖。回退与验证边界见 [补丁说明](patches/README.md#命令菜单焦点补丁1010)。

## 1.0.8 更新

移动端底部采用固定统计行：Activity（轮次/步数/速度）、Usage（Token/命中）和上下文圆环固定在首行；交接按钮及其他扩展按原顺序独占后续行。Activity 和圆环保留内容宽度，Usage 空间不足时省略，仍可通过原生提示和弹窗查看完整读数。仅调整当前 Composer Dock 布局根的网格位置和外边距，不移动 React 节点，不改变扩展内部布局或桌面排版。

适配 `(max-width: 1023px) and (pointer: coarse)`。会话切换、重连替换节点时重新标记当前 Dock，离开移动断点或卸载时移除标记和监听器。本次不需要运行宿主补丁脚本。

## 1.0.7 更新

新增「设置 → 正文宽度」独立页面。移动端正文宽度控制默认关闭，打开开关、输入宽度并点击「应用」后生效；最窄保持当前 DSH 原生正文宽度，关闭时移除独立样式。仅调整主聊天区宽度，不修改输入框、侧栏、手势或原有的左对齐方式；偏好保存在当前浏览器。

## 1.0.6 更新

同一会话短暂重连时，保留最后成功显示的模型、权限按钮、统计、上下文和费用，新数据到达后原位替换，减少输入区下方先清空再恢复的跳动。权限恢复前保留显示但禁止操作；首次加载和不同会话之间不复用旧显示。

这项修复包含针对 **DSH 0.2.2-rc.5** 的宿主前端补丁。仅安装或升级移动插件不会自动修改宿主文件：需要按 [补丁说明](patches/README.md) 显式应用、重新加载插件并刷新页面。补丁脚本、测试随包提供，本机备份和部署记录不发布。宿主升级后需重新核对兼容性。

本项目基于 `dsh-web-mobile` 的输入区适配与手势功能，维护独立的轻量 DSH 客户端插件。

---

## 一、 功能特性总览

1. **输入框紧凑化与留白优化**：消除原生输入框在手机端高达 29px 的无效纵向留白，确保单行输入卡片高度控制在 78px，扩大消息流可视区域。
2. **移动端对话正文宽度控制**：设置页中默认关闭；开启后可输入正文宽度并点击应用，最小值保持当前 DSH 默认正文宽度，上限保留 8px 屏幕边距。关闭时移除本功能的独立样式，不改动 DSH 官方宽度设置；输入框、侧栏和手势保持原有行为。偏好保存在当前浏览器。
3. **底部性能与用量固定统计行**：
   - `activity`、`usage`、ContextMeter 同处第一行；仅 Usage 可收缩省略，圆环保留百分比；
   - 交接及其他扩展全宽排在后续行，保持内部布局与点击行为；
   - 用 CSS Grid 和局部属性标记排列现有节点，**不移动 React DOM 节点层级**，规避重连/卸载时的 #104 陷阱。旧版独立 TPS 读数仍沿用原有占位叠放兼容逻辑。
4. **对话页双向滑动手势引擎**：
   - **左边缘右滑**（屏幕左侧 45% 区域）：滑出/收起左侧抽屉式会话列表；
   - **右边缘左滑**（屏幕右侧 45% 区域）：调出/收起右侧 Files 工作区文件树；
   - **8px 轴锁定**、**轻拂速度惯性判定（Fling）**、**代码块横滑避让**与**释放后防点击穿透守卫（Click Swallowing）**。

---

## 二、 核心文件清单与作用位置深度剖析

核心功能按样式、任务和手势拆分维护：

```text
dsh-mobile-lite/
├── package.json                          # DSH 插件规范清单
├── cordis.patch.yml                      # DSH 插件注册元信息
├── tsconfig.json                         # 宿主端 TypeScript 配置
├── tsconfig.client.json                  # 客户端 TypeScript 编译配置
├── scripts/
│   └── build-client.mjs                  # 打包打包脚本（生成 DSH ModuleLoader 格式）
├── lib/
│   ├── index.js                          # 宿主端编译产物
│   └── client.js                         # 浏览器端打包产物（90KB 最终交付件）
└── src/
    ├── index.ts                          # 宿主端手动保护开关接口（不自动注入）
    └── client/
        ├── index.ts                      # 客户端总装入口（挂载样式、手势与任务）
        ├── runtime.d.ts                  # 本地 ClientContext 类型垫片
        ├── core/
        │   └── reconciler-core.ts        # 极简任务契约接口声明（ReconcilerTask）
        ├── styles/
        │   ├── composer-and-stats.css    # 【提取件】纯 CSS 样式定义
        │   ├── sidebar-mask.ts           # 左侧栏遮罩透明化，保留官方点击收起
        │   └── styles.ts                 # 将 CSS 包装为 TS 字符串导出
        ├── components/
        │   └── open-files-panel.ts       # 【提取件】右侧 Files 触发器
        └── effects/
            ├── stats-line.ts             # 【提取件】性能用量定位与 DOM 观察器
            ├── sidebar-swipe.ts          # 【提取件】双向滑动手势引擎
            ├── gesture-guard.ts          # 【提取件】手势冲突避让与点击吞噬守卫
            └── phone-chrome.ts           # 轻量桥接层（断点检测、外壳打标与清理）
```

---

### 详细文件作用解析表

| 文件路径 | 对应提取文件 | 作用的具体 DOM 位置 / 区域 | 解决的核心问题与技术实现机制 |
| :--- | :--- | :--- | :--- |
| **`src/client/effects/stats-line.ts`** | `feature1-stats-line.ts` | 当前 Composer Dock、真实统计项与 ContextMeter 根 | 只为实际网格项打标，圆环仅从插槽之外的直属宿主节点识别。局部 MutationObserver 与既有低频重锚覆盖异步挂载、重连和会话切换；退出时清理标记、监听器与定时器。React 节点不搬移；旧版 TPS 保留占位叠放兼容逻辑。 |
| **`src/client/styles/styles.ts`**<br>（`composer-and-stats.css` 同步保留提取规则） | `feature1-composer-and-stats.css` | 输入框及带标记的 `[data-composer-dock]` | 运行时只注入 `styles.ts`。移动端固定三项统计首行，Usage 可省略；扩展项跨整行并清除布局根的自动外边距，保持内部控件和弹窗原样。输入框工具栏规则独立保留。 |
| **`src/client/effects/sidebar-swipe.ts`** | `feature2-sidebar-swipe.ts` | **全页面全局手势捕捉**：<br>`document` 上的 `pointerdown`、`pointermove`、`pointerup`、`touchmove`（捕获阶段 `capture: true`） | **1. 双族手势路由（Dual Family）**：按触摸起点 `clientX` 划分，屏幕左侧 45% 归为抽屉手势，右侧 45% 归为 Files 手势；抽屉打开时内部向左拖动判定为关闭。<br>**2. 8px 轴锁定（`tryLock`）**：移动满 8px 时裁决主轴，水平占优则锁定横滑并调用 `event.preventDefault()` 阻止纵向滚动；垂直占优则释放让位给页面原生滚动。<br>**3. 双重裁决标准**：滑动距离超过屏幕宽度的 16% 或瞬时速度达到 `0.45 px/ms`（轻拂 Fling）即判定触发。<br>**4. 动作执行**：左侧调用 `ctx.layout.toggleSidebar()`，右侧调用 `filesToggleFn()`。 |
| **`src/client/components/open-files-panel.ts`** | `feature2-open-files-panel.ts` | **顶栏及右侧边栏控件**：<br>`[data-sidebar-right-expand]`<br>`[data-sidebar-right-toggle]` | **右侧文件树触发器**：<br>通过 `click()` 触发宿主原生的右侧栏展开与收起按钮；在无按钮的旧版上自动回退至修改外壳属性 `data-aionui-explorer-open`。 |
| **`src/client/effects/gesture-guard.ts`** | `feature2-gesture-guard.ts` | **全局手势冲突拦截器** | **1. 冲突避让**：在弹窗模态（`[aria-modal="true"]`）、全屏遮罩、代码块内部横滑、划词选择文本或悬浮拖拽时主动让出手势。<br>**2. 吞噬点击穿透（`markGestureConsumed`）**：手势释放后，在 300ms 窗口期内拦截接下来的合成 `click` 事件，防止手指松开时误触底下的会话行或操作按钮。 |
| **`src/client/effects/phone-chrome.ts`** | 轻量胶水层 | **`AppFrame` 外壳根节点**：<br>`[class*="frame"]:has(> [class*="sidebarCol"])` | **1. 响应式监听**：监听 `(max-width: 1023px) and (pointer: coarse)`。<br>**2. 外壳打标与清理**：匹配移动端时自动在 frame 上设置 `data-mobile-nav="frame"`，使 CSS 选择器精准生效；退出或卸载时自动移除属性。<br>**3. 节点定位**：导出 `getFrame()` 供各组件安全寻址。 |
| **`src/client/core/reconciler-core.ts`** | 极简类型文件 | 编译期类型 | 导出 `ReconcilerTask` 接口，使 `stats-line.ts` 保持原样而无需引入原工程的调度核心。 |
| **`src/client/index.ts`** | 客户端总装入口 | DSH Client 运行时 | 声明依赖 `inject: ['layout']`，通过 `ctx.effect` 挂载样式、启动 `statsTask.ensure()` 并调用 `installSidebarSwipe()`。 |
| **`src/index.ts`** | 宿主端入口 | DSH 服务端 Loader | 注册受认证的保护状态读取与开关操作接口；启动不注入，仅显式操作执行原有变换并更新资源缓存。 |

---

## 三、 构建与安装使用说明

### 1. 本地重新编译构建
仓库已提交预编译产物。开发时在源码目录安装构建依赖后执行以下命令。分发测试使用 Node.js 24.4+、npm 和临时安装目录，离线检查安装包及缺少解析库时的行为。
```bash
npm install --include=dev --legacy-peer-deps
npm run build
npm run test:distribution
```
执行过程会自动完成两步：
1. `tsc` 编译 TypeScript；
2. `scripts/build-client.mjs` 将所有子模块组装成单文件 `lib/client.js`，包含标准的 `window.__ModuleLoader__.load({ id: "dsh-mobile-lite", factory: ... })` 包裹层。

### 2. 在 DSH 中加载运行
通过 DSH「插件 → 添加插件」安装本地 `dsh-mobile-lite` 目录，已有安装则重新安装/加载该目录。构建后需通过插件管理器发布新产物并刷新当前页面；仅改写 `lib/client.js` 不保证浏览器缓存自动更新。

### 3. 真机验证方法
1. 在手机浏览器或 DSHA 内打开 Web 页面；
2. **手势测试**：
   - 从屏幕**左侧边缘 45% 内向右滑动**，左侧会话抽屉平滑滑出；
   - 在抽屉上向左滑，抽屉平滑收起；
   - 从屏幕**右侧边缘 45% 内向左滑动**，右侧 Files 文件树面板展开；
3. **输入框与统计测试**：
   - 打开任意会话，输入框卡片紧贴底部且上下留白明显变窄；
   - 首行依次显示 `activity`、`usage` 和带百分比的上下文环；窄屏或数字增长时 Usage 省略，其余两项不换行；
   - 交接按钮和其他扩展位于后续整行，按钮及弹窗仍可操作；
   - 切换会话、短暂重连及进出移动断点后无重复标记、残留定位或输入区白屏。
