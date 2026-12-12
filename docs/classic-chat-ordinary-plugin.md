# classic-chat 改为普通插件

classic-chat 不再属于 DSHA 固有插件。新 Full 包不预装；已完成身份迁移的旧环境可作为普通插件管理，保留插件版本与启用状态，可禁用、导出、更新、删除。当前 `0.3.0-alpha.1`（`versionCode=166`）Lite 保留七个基础控制脚本，但无容器热更载荷，刷入不会执行这项历史迁移。

## Full / Lite 提交位置

遵循 [BUILD.md](../BUILD.md) 的现行规则：Full 容器文件位于共享 `rootfs-overlay/`；未来需要 Lite 容器热更时，手工选择文件放入 `lite-update/rootfs-overlay/`，当前仅有 `.gitkeep`。Full 与 Lite 均从 `magisk-module/scripts/` 打包全部七个基础脚本，基础脚本不是 `lite-update/scripts/` 中的可选载荷。Lite 不复制共享 overlay，也不执行历史 patches。安装器不硬编码插件名。

- `rootfs-overlay/root/.dsh/rootfs-migrations/ordinary-plugins.py`：幂等迁移工具。普通模式迁移已有安装；`--fresh` 只允许离线目录，清除旧基准底包中的预装实体、注册、清单和立牌。
- `tools/dynamic-rootfs-merge.sh`：复制 overlay 后、扫描插件前，以 `--fresh` 执行迁移目录内的 Python 文件，避免 Full 从旧基准底包重新带回 classic-chat。
- `magisk-module/patches/patch-migrate-ordinary-plugins.sh`：历史 Lite 迁移入口，曾使用 rootfs 内的 Python 执行迁移，不依赖 Android 宿主安装 Python；现仅供审计，不打包或执行。
- `magisk-module/customize.sh`：Full 保留数据安装也执行普通模式迁移。
- 注册脚本、自愈脚本、历史补丁与公开底包导出器不再把 classic-chat 自动注册成固有插件。

历史版本曾先后使用“补丁放 scripts”和 patches 隔离规则；当前均不适用于 Lite 发布载荷。`patches/` 与 `magisk-module/patches/` 源码暂留用于历史审计，不属于当前 Full / Lite 打包输入。

## 历史 Lite 的迁移行为

以下说明仅记录旧版携带迁移补丁时的行为。旧版第 1 步选择音量 + 后，先覆盖通用 overlay，再执行补丁：

1. 从 `dsha-builtin.txt` 移除 classic-chat，清除旧 `dsh-classic-chat-installed` 立牌。
2. 将原 `/root/dsh-classic-chat` 权威实体迁入 `/root/.dsh/plugin-src/dsh-classic-chat`。如目标已有旧副本，先留存到 `/root/.dsh/plugin-migration-backups/dsh-classic-chat-*/previous-plugin-src`。若 profile 已明确指向普通版，则保留普通版，旧底模留存为 `previous-builtin`；npm 安装的普通版保持原样。
3. 将旧 `link:/root/dsh-classic-chat` 依赖与两层模块链接对齐到普通插件目录；保持 bundles、禁用标记和其他依赖不变。
4. 没有旧实体时不重新安装；重复执行不新增备份，不重新启用。用户删除普通插件后，再次执行该迁移也不会恢复它。

APK 会从自身 assets 覆盖插件注册脚本。因此配套 `magisk-apk` 提交同步去掉 fallback 固有身份，并让显式启用从 plugin-src 解析实体。建议同时更新 APK。旧 APK 配迁移后的非空固有清单仍按普通插件显示，但缺失清单后的 fallback、重新启用解析等行为不能视为已兼容。

旧版第 2 步独立选择是否覆盖 7 个控制脚本：start、stop、status、term、lan-proxy、idle-freezer、block-guard。

当前 Lite 保留全部七个基础脚本，不携带上述历史补丁、共享 overlay 或新的 DSH / Node / Ubuntu 底包，也不会自动更新 APK。空容器热更不写入已有 rootfs；安装器独立询问是否覆盖 `/data/adb/dsha/scripts/`，仅在用户确认后应用，拒绝或超时跳过。后续包有显式容器载荷时才另行询问是否应用。本轮清空历史补丁与容器热更不代表脱敏 rootfs 复制了本机全部状态。

## 验证

`python3 scripts/test-ordinary-plugin-migration.py` 使用隔离假 root，覆盖启用/禁用、冲突目录备份、重复执行、删除后不恢复、Full 清理、异常输入、普通插件列表与构建包边界。真机刷入会停止 DSH，需在结束当前会话后进行；隔离验证不等于已完成真机刷入测试。
