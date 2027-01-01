# Lite 热更新载荷

当前容器更新包含状态悬浮条、任务通知、Smooth Stream、QuickChat Gesture、设备指南、原生局域网登录适配、Mobile Lite 和插件导出修复。

- `/root/dsha-status-overlay/` 0.2.0 与 `/root/dsha-task-notifier/` 0.3.0：兼容传统与 PTC 工具、新旧流式事件、提问、审批结果和多会话结束判定。只更新容器即可，不改变启用状态、默认模式或 APK。重启后端后生效。旧 APK 的决定文件没有请求 ID，手机一次只承接一个审批，并发的其他审批走原 Web 链。回退时需恢复升级前备份的两个插件目录，仅刷不含这些文件的旧 Lite 不会撤销覆盖。

- `/root/dsh-smooth-stream/` 从 `0.12.4` 更新到 `0.12.5`（仅包含干净发行文件，不含 `node_modules`、`dist` 或开发测试文件），适配 DSH `0.4.0-alpha.2` 的新旧 DOM 追加标记与空行间距兼容、监听收敛与长历史折叠回归。升级原地覆盖 `/root/dsh-smooth-stream/`，保留原有 `node_modules/@deepseek-ai/schemastery` 软链、`dsh-smooth-stream-installed` 标记、`dsha-builtin.txt` 及用户配置；若设备此前通过插件管理器在 profile 中另行安装了外部副本，需由用户按需切回内置 `link:/root/dsh-smooth-stream`。

- `/root/dsh-quickchat-gesture/` 更新到 `1.0.4`，修复侧边栏全局面板及内置插件页标签内嵌 `dshmarket` 时的返回手势识别（先关闭灯箱 / 确认弹窗 / 主题全屏预览等子层，再通过 `ctx.layout.selectPanel(null)` 退出面板，避免误点 SVG 按钮或 `Back to top` / `返回我的备注` / `backup` 等非导航按钮），保留 `1.0.3` 的 DSH 0.4.0 插件页窄屏双栏适配与旧版兼容，以及 `1.0.2` 的 QuickChat 前后台连接管理。

- `/root/dsha-device-shell-guide/` 更新到 `0.1.25`。常驻提示概括手机 MCP 的原生业务、界面操作、共享存储按需挂载（默认仅挂 `/sdcard/Download/DSHA`，按需申请 `/mnt/手机存储`）与三类独立审批安全规则；具体工具与操作由 `skills/` 下的技能按需说明。与 `start.sh`、`term.sh`、`idle-freezer.sh`、`storage-guard.sh` 协同更新：两步均按音量 + 才会安装，单侧确认保留原引导。重新启动后端并新建标准会话验证；不覆盖用户的技能和指令。手机 MCP 按实际客户端能力选择按需或全量加载，见[运行说明](../README.md#设备指南与手机工具按需加载)。备用引导仍按需通过 `NODE_PATH` 加载 `@deepseek-ai/dsh-llm`。

- `/root/.dsh/dsha-lan-proxy.js` 保持 wildcard 3081 监听，只转发当前 LAN 接口的请求；不再代持登录、生成 LAN Token 或重放 401/403。配套 `dsha-lan-config.js`、`dsha-lan-runtime.js`、`dsha-lan.patch.yml` 提供动态 LAN 地址与原生来源校验，签名 Cookie 和配对继续由 DSH 管理。
- `/root/.dsh/dsha-startup-log.js` 与 `dsha-startup.patch.yml` 提供启动阶段事件（插件加载状态与错误日志），由 `start.sh` 转发给 APK 启动页并汇入诊断日志。
- `/root/dsh-mobile-lite/` 从 1.0.15 更新为 1.0.16。修复输入框内部「+、权限、上传」按钮挤压重叠，保持上传按钮 28×28、模型自动折叠及输入框外统计行规则不变。插件仍自带按需加载的 TypeScript 6.0.3；保留旧备份和启用状态，不添加全局 TypeScript。随载荷提供静态布局检查及其样式源文件；更新后刷新页面加载新样式，不自动应用宿主补丁。
- `/root/.dsh/plugin-manager.py` 更新插件导出：支持“逐个导出”为标准 npm pack 布局 `.tgz`（可用 dsh 官方安装器安装）和“合并导出”为单个扁平结构 `.tar.gz`（仅本终端导入并附带依赖）；含 `link:` / `file:` 等本机依赖的插件会标记为仅本终端，只能合并导出。

以后需要发布新的容器热更新时，显式放入本目录：

- `rootfs-overlay/`：按容器内的相对路径放置需要更新的文件。
- `scripts/`：保留占位，不作为基础脚本打包来源。基础脚本（start、stop、status、term、lan-proxy、idle-freezer、block-guard）统一来自 `magisk-module/scripts/`，始终全部进入 Lite。
- `coordinated-update.list`：声明必须容器/基础脚本两侧一起更新的文件。构建验证每项实际存在；安装器按声明选择，不硬编码业务文件名。

本次原生 LAN 迁移必须两步均按音量 +。只确认一侧时，协同 LAN 文件保留原版，其他已确认更新照常应用；每步超时默认跳过。装载升级后的 DSH 后，远端打开干净的 `http://手机IP:3081/` 并走原生配对，之后网络/IP 变化不重启主服务。新 IP 可能需要重新配对，旧 QR/Cookie 不承诺跨地址迁移。构建忽略 `.gitkeep`，不会自动复制 Full 共享 overlay 或历史现场补丁。
