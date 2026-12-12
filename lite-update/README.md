# Lite 热更新载荷

`0.3.0-alpha.1` 的更新已纳入 Full 底包，本目录当前为空。Lite 包只包含安装器、模块元数据和生命周期外壳，不附带共享 overlay、基础控制脚本或历史现场补丁。

以后需要发布新的热更新时，显式放入本目录：

- `rootfs-overlay/`：按容器内的相对路径放置需要更新的文件。
- `scripts/`：仅放需要更新的基础控制脚本（start、stop、status、term、lan-proxy、idle-freezer、block-guard）。

安装器只在存在相应载荷时询问音量键确认，超时默认跳过。没有载荷时不会改写已有容器文件或基础控制脚本。构建忽略 `.gitkeep`；不会自动从 Full 的 `rootfs-overlay/`、`magisk-module/scripts/` 或历史 `patches/` 复制文件。
