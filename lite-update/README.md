# Lite 热更新载荷

当前容器更新包含 QuickChat Gesture、设备指南、局域网代理和 Mobile Lite。

- `/root/dsh-quickchat-gesture/` 更新到 `1.0.2`，配合新版 APK，在收起抽屉时暂停连接重试，回到前台时立即请求重连。

- `/root/dsha-device-shell-guide/` 更新到 `0.1.20`。只有备用引导需要创建消息时，才从启动脚本设置的 `NODE_PATH` 加载 DSH 自带的 `@deepseek-ai/dsh-llm`。无需单独安装依赖。

- `/root/.dsh/dsha-lan-proxy.js` 修复同一浏览器在 3081 反复登记的问题。安装后将「局域网访问」关闭再打开一次，刷新远端页面。代理在内存中按浏览器保存登录，重启代理后可能需要重新输入局域网 Token。更换 Token 时旧连接和旧登录均失效。
- `/root/dsh-mobile-lite/` 从 1.0.14 更新为 1.0.15。插件自带 TypeScript 6.0.3，开启输入法保护时才加载。解析库缺失或损坏时仍可侧滑。此更新保留旧备份和插件启用状态，不添加全局 TypeScript。

以后需要发布新的容器热更新时，显式放入本目录：

- `rootfs-overlay/`：按容器内的相对路径放置需要更新的文件。
- `scripts/`：保留占位，不作为基础脚本打包来源。基础脚本（start、stop、status、term、lan-proxy、idle-freezer、block-guard）统一来自 `magisk-module/scripts/`，始终全部进入 Lite。

只应用本次修复时，第 1 步按音量 + 更新容器文件，第 2 步按音量 - 跳过七个基础脚本。每步超时均默认跳过。更新后重新启动 DSH 服务并刷新 QuickChat。构建忽略 `.gitkeep`，不会自动复制 Full 共享 overlay 或历史现场补丁。
