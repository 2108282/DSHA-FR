# dsh-mobile-lite 宿主补丁

## 1.0.15 私有 TypeScript 运行库

`vendor/typescript/typescript.cjs` 来自 [Microsoft TypeScript 6.0.3 官方 npm 包](https://registry.npmjs.org/typescript/-/typescript-6.0.3.tgz) 的 `lib/typescript.js`。文件内容保持原样，扩展名改为 `.cjs`，以便在 ESM 插件中按 CommonJS 读取。随包保留 [Apache-2.0 许可证](../vendor/typescript/LICENSE.txt)和[第三方声明](../vendor/typescript/ThirdPartyNoticeText.txt)。不包含 `tsc`、`tsserver` 或类型声明库。开发时重新编译才需要独立的 `tsc`。

`patches/typescript.mjs` 在显式开启保护时校验并加载私有运行库，成功后在当前模块内复用。加载失败可在补齐插件文件后重试。设置查询与关闭操作通过已应用的格式 2 记录核对三个目标和原始备份的 SHA-256，无需重新生成代码。旧手动记录需要先显式验证迁移。命令行生成候选和手动应用补丁也会按需使用同一运行库。

更新运行库时先核对官方包的 `dist.integrity`，同步替换上述三个文件，更新加载器中的版本与 SHA-256、`devDependencies` 及本文。执行 `npm run test:distribution` 检查实际打包内容、解析器缺失与损坏、模拟侧滑、开关重试及无解析器恢复。

## 历史会话与菜单输入法保护（1.0.14 手动设置开关）

在已有「设置 → Mobile Lite」中打开“启用输入法保护”后，`src/index.ts` 的受认证操作接口使用当前 `profileContext.installAnchor` 确定 DSH 安装根目录，并使用 `clientModules.clientPath('@deepseek-ai/dsh-client-ui-conversation')` 锁定实际发布的 conversation bundle。没有按 DSH 版本字符串白名单放行；准入依据是下述精确 AST 形状、唯一目标和当前 bundle 路径一致。关闭开关校验后恢复原始备份，操作后均需刷新页面。开关作用于整个 DSH 安装，同一安装的多个 profile 共用磁盘补丁。

三个目标仍由原有变换处理：`InputBar.tsx` 保存“+”按钮操作前的 caret 范围并将焦点移到按钮；编辑器绑定逻辑在 `setRootElement` 时临时禁用编辑能力，再恢复此前状态；浏览器 bundle 同时应用上述两项。本次没有替换输入法方案或更改原焦点行为。

所有三个文件先完成结构转换与写入前哈希复核，再记录备份和候选。每个文件在同目录临时文件内完整写入、校验哈希，再复核目标哈希并原子替换。应用及恢复中途失败均尝试回滚已替换的前序目标。脚本按安装路径加锁，重复执行幂等；每次显式开关操作确认完成后均调用当前 Host 的 `clientModules.rebuilt()`，包括磁盘文件原本已处于请求状态的情况。目标缺失、多个候选、未知结构、已有补丁标记但没有匹配备份、目标在检查后变化时均拒绝覆盖。状态记录和备份保存在 DSH home 下 `.dsh-mobile-lite/<安装根哈希>/command-menu-focus/`，跨同一 DSH home 的多个 profile 共用。

没有自动注入钩子，也不订阅模块图或 rebuild 事件。输入法保护在插件激活时仅注册接口；打开设置及“刷新状态”仅 GET `/plugins/dsh-mobile-lite/command-menu-focus-status`，不创建备份或写入宿主。显式操作开关才向 `/plugins/dsh-mobile-lite/command-menu-focus` POST `{ enabled: boolean }`；接口要求认证、同源 JSON 和专用请求头。宿主升级覆盖补丁后需重新打开开关，不会在启动时自动重应用。资源更新失败时可点击“重试生效”，重复同一目标状态操作。既有重连显示补丁的四包缓存刷新保留，不执行文件注入。手动候选、应用及回退命令仍可用于维护。

当前 root 绑定行为解释及 named slots 的兼容边界仍沿用 1.0.11 文档：

Session 复用的 Lexical 编辑器保留模型选区；`setRootElement` 绑定 DOM 时会直接提交完整重绘，绕过普通编辑器 update 的外部选区保护。同步 DOM 选区可能使 Android WebView 聚焦输入框并唤起输入法。移动插件样式存在且匹配 `(max-width: 1023px) and (pointer: coarse)` 时，本补丁在绑定前移除输入节点自身继承的焦点，保存编辑能力、暂时关闭编辑能力完成 root 绑定，再用 `finally` 恢复。原有 editable prop 同步 effect 保持不变。解绑时仅移除该输入节点自身的焦点；不抢其他控件焦点，不清除模型选区、草稿和撤销历史，不修改用户点击输入框及键盘导航的处理器。桌面和插件停用时沿用原绑定路径。

本实现针对当前 Composer 使用的节点；未使用 Lexical named slots。未来增加 named slots 或升级宿主时，须重新检查 `setEditable` 是否会额外触发选区同步。仅跳过 selection focus 的 tag 不足以阻止 Chromium 设置 DOM 选区时的隐式聚焦；提前进行空 update 的 tag 也可能在 root 绑定前被消费。

旧手动记录仅在三个当前文件都严格匹配旧 `after`、每个原始备份都匹配 `before`、原有 transform 结果与当前字节完全一致时，才可在显式操作中复制到新 home 状态。只读状态检查不迁移。绝不改写旧记录或备份，也不覆盖已存在的新记录；不满足全部条件则拒绝。每轮更新使用唯一备份目录并将旧记录归档，禁止覆盖原始备份。

```bash
npm run patch:command-menu
npm run test:command-menu
npm run test:editor-root
npm run patch:command-menu:apply
npm run build
```

默认无参数只生成候选，`--apply` 写入当前安装，`--restore` 在目标哈希仍与该记录吻合时恢复备份。设置开关不依赖手动运行这些命令；命令行不会替当前 Host 发布资源，需另外通过 `clientModules.rebuilt()` 更新 bundle 并刷新页面。

回归覆盖原菜单处理器、root 绑定生命周期、无固定版本门槛的显式应用、幂等、原子写/恢复失败回滚、严格旧记录导入、只读状态零写入、认证接口契约及客户端 GET/POST 传输。所有临时安装和接口替身测试均不能证明 Android 输入法、真实 DOM 选区及非空草稿光标的实机表现。

在实际安装上应用前，需先运行回归测试和构建；当前会话尚未完成 Android IME 实机验证。

## 命令菜单焦点补丁（1.0.10）

此为 1.0.10 的历史说明。1.0.14 保留下述转换逻辑，但由设置开关显式触发，根据唯一 AST 结构应用，不再以 `0.2.3-alpha.3` 版本字符串作为准入条件。

- `command-menu-focus.mjs` 仅修改宿主 `dsh-client-ui-conversation` 的 `InputBar.tsx` 和对应 `lib/client.js` 中“+”按钮的处理器及专用插入范围引用。共享工具栏处理器、菜单选中回调和草稿写入保持不变。
- 插件样式标记存在且匹配 `(max-width: 1023px) and (pointer: coarse)` 时，主指针按下“+”先保存 Lexical 模型插入范围，再阻止默认行为并将焦点移至按钮。鼠标兼容事件保留同一范围，点击用该范围切换菜单，取消指针操作时清除快照。这样也覆盖编辑器仍有 DOM 焦点但输入法已手动收起的情况；已打开的输入法会随焦点转移收起。桌面和插件停用时沿用原逻辑。
- 当前宿主编辑器已经用 `SKIP_DOM_SELECTION_TAG` 保护未聚焦时的程序写入；选择命令、文字和引用仍走原有范围和草稿版本校验。直接点击输入框继续正常编辑。
- 键盘/辅助技术产生的非指针激活（`click.detail === 0`）保留原来的编辑器聚焦，使方向键和 Enter 仍由编辑器菜单键图处理。此补丁不修改业务弹窗自身的焦点恢复策略。
- `command-menu-focus.local/` 存放本机备份、候选和 SHA-256 部署记录，忽略且不发布。应用前检查 CLI 与目标包版本、唯一 AST 目标和文件哈希；每个目标写入前再次核对刚校验的哈希，apply/restore/stage 共用排他锁。此锁只约束本脚本，不能阻止任意外部进程并发改文件。重复应用不覆盖；回退遇到其他修改会拒绝。
- 从 1.0.9 迁移须先用未改动的旧脚本 `--restore`，核对宿主恢复到 `before` 哈希，再将旧 `deployment.json`、`originals/`、`staged/` 及旧脚本归档到本机目录后生成新部署记录。此次旧记录保留在 `command-menu-focus.local/archive/v1.0.9/`，原始备份未丢弃。

在插件目录执行：

```bash
npm run patch:command-menu
npm run test:command-menu
npm run patch:command-menu:apply
npm run build
```

通过插件管理重新加载本地插件，以 `clientModules.rebuilt` 发布宿主新产物，再刷新现有页面一次，无需重启 DSH。应用后可再次执行测试，脚本会核对备份与部署哈希。回退：

```bash
node patches/command-menu-focus.mjs --restore
```

回退后同样重新加载插件并刷新页面。宿主升级会覆盖补丁，应先核对新版本，不得跳过版本检查。单元检查覆盖真实源码和 bundle 的按钮处理器、保留范围、移动/桌面/停用分支及其他字节不变；不能代替手机输入法、菜单插入和可访问性的实机验证。

本机 1.0.10 验证：45 项处理器/语法/字节范围/部署写入保护检查通过，构建与发布白名单检查通过；两个安装目标与部署记录哈希一致。插件管理停用、启用均返回 `changed: true`、`application: applied`、无警告，手机现有页面已刷新。手机坐标触摸观察到空草稿仍聚焦且软键盘收起时，按“+”能正常打开菜单并移除编辑器焦点，不唤起键盘；菜单关闭及未聚焦再打开也已观察。手机输入工具向 contenteditable 写测试文字后回读仍为空，未重复写入或发送消息，因此非空草稿中段/选区的插入准确性仅有处理器单元检查与源码审查，未列为实机通过。测试结束为空草稿、菜单关闭、键盘收起。本机详细记录在不发布的 `command-menu-focus.local/verification.json`。

---

本修复针对当前安装的 DSH 0.2.2-rc.5，配合移动端已启用的 dsh-mobile-lite；不修改首次加载和会话切换的产品流程。

## 原因与修改

- SessionManager.handleConnected 原来对每个 ProjectionValueStore 调 clear，导致统计、上下文和费用瞬间变为 undefined。
- 重连现在仍清空权威 rows 和水位；另存五个只读显示值：sessionStats、tokenUsage、contextPressure、contextBreakdown、queryBalanceCost。
- faceOf/get/values/seqOf 仍只读权威数据；仅 UI 会话适配器通过 displayFaceOf 读取旧显示。
- 新 sequenced 值替换旧显示；权威完整基线遗漏的能力、会话不存在或迁移状态清除显示缓存。缓存检查点不能覆盖此前已连线显示。
- 模型触发器按 directory 身份缓存最后确认的名称和推理级别；加载时禁用，失败后保留菜单重试。
- 权限触发器按 sessionId 缓存已确认显示。目录与会话基线无论谁先返回都保留旧按钮，期间禁用、关闭菜单与确认框，不把旧值用于授权或提交。
- 在桌面断点或未启用移动插件时，重连仍遵循原始行为。

## 文件与验证

- reconnect-display.mjs：先生成 staged 候选，--apply 校验安装版本并备份后部署，--restore 在已部署哈希仍吻合时回退。
- originals/：部署前的十个原始文件；deployment.json：精确目标与前后 SHA-256。
- staged/：与部署产物一致的候选源码及浏览器脚本。
- test-reconnect.mjs：执行源码和实际 bundle 内类的恢复、替换、隔离检查，并检查所有浏览器脚本和 TS/TSX 语法。
- verification.json：从现有 http://127.0.0.1:3080/plugins/events 取得资源图，再按实际公布的 URL 获取四个脚本的验证结果。

当前检查通过 22 项；实际服务四个资源均返回 200 且含修复。没有浏览器 DOM/控制台工具，尚未完成手机上真实短断线的视觉验证。原始 source map 对应上游发布产物，不对应本地补丁偏移。

## 应用与回退

此历史重连脚本使用容器内的 `/usr/local/lib/node_modules/@deepseek-ai/dsh` 和插件私有的 TypeScript。其他宿主安装路径需先调整脚本中的路径，请勿跨版本应用。

在插件目录执行：

```bash
node patches/reconnect-display.mjs
node patches/test-reconnect.mjs
node patches/reconnect-display.mjs --apply
```

无参数只生成候选；测试通过后显式 `--apply` 才修改宿主文件。随后在 DSH 插件管理中重新加载移动插件，并刷新现有页面一次。

`originals/`、`staged/`、`inspection/`、`deployment.json` 和 `verification.json` 均是本机生成或检查文件，不提交仓库、不包含在发布包中。部署脚本会在目标机器重新生成备份与部署记录。

## 生效与维护

刷新现有页面一次，保证驻留的模型/权限组件和投影实例全部采用新实现。此后正常同会话短暂重连应保留读数，收到新值后直接替换。

本次涉及四个 DSH 宿主前端包，不是只改插件 CSS。工作区和实际安装副本的移动插件 Host 入口通过 clientModules.rebuilt 发布完成的浏览器产物，不重启 DSH 进程。

DSH 升级可能覆盖安装目录补丁；脚本明确拒绝在其他版本应用，需要重新核对源码，不应直接跨版本复用。

回退：在插件目录运行 `node patches/reconnect-display.mjs --restore`，然后重新加载移动插件以发布恢复的产物并刷新现有页面。若目标文件已有其他修改，脚本拒绝覆盖，需人工核对。
