# Lite 热更新载荷

`0.3.0-alpha.1` 的容器更新已纳入 Full 底包，本目录当前仅有占位文件。Lite 包保留安装器、模块元数据、生命周期入口和 `magisk-module/scripts/` 的全部七个基础控制脚本，不附带共享 overlay、历史现场补丁或 rootfs。

以后需要发布新的容器热更新时，显式放入本目录：

- `rootfs-overlay/`：按容器内的相对路径放置需要更新的文件。
- `scripts/`：保留占位，不作为基础脚本打包来源。基础脚本（start、stop、status、term、lan-proxy、idle-freezer、block-guard）统一来自 `magisk-module/scripts/`，始终全部进入 Lite。

安装器仅在存在容器载荷时询问是否应用容器更新；当前为空，不改写已有 rootfs。七个基础脚本另行询问是否覆盖 `/data/adb/dsha/scripts/`，用户确认后才应用，拒绝或超时默认跳过。构建忽略 `.gitkeep`；不会自动从 Full 的共享 `rootfs-overlay/` 或历史 `patches/` 复制文件。
