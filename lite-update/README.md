# Lite 热更新载荷

当前容器更新仅覆盖已有 Full 环境的 `/root/dsh-mobile-lite/`，将 1.0.14 更新为 1.0.15。插件自带 TypeScript 6.0.3，开启输入法保护时才加载。解析库缺失或损坏时仍可侧滑。此更新保留旧备份和插件启用状态，不添加全局 TypeScript。

以后需要发布新的容器热更新时，显式放入本目录：

- `rootfs-overlay/`：按容器内的相对路径放置需要更新的文件。
- `scripts/`：保留占位，不作为基础脚本打包来源。基础脚本（start、stop、status、term、lan-proxy、idle-freezer、block-guard）统一来自 `magisk-module/scripts/`，始终全部进入 Lite。

只应用本次修复时，第 1 步按音量 + 更新容器文件，第 2 步按音量 - 跳过七个基础脚本。每步超时均默认跳过。更新后重新启动 DSH 服务并刷新 QuickChat。构建忽略 `.gitkeep`，不会自动复制 Full 共享 overlay 或历史现场补丁。
