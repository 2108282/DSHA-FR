---
name: dsha-device
description: 本机设备信息、定位、传感器、手电筒、振动、文件读写导出、共享存储按需挂载（/mnt/手机存储）及容器宿主操作说明。不是 App 操作或远程设备。
---

只在这些设备、导出或共享存储挂载任务确有需要时查询本机运行时桥帮助。凭据只在本机使用，不输出凭据或含凭据的 URL。

```sh
T=$(cat /root/.dsh/.bridge_token) && test -n "$T" && curl -fsS "http://127.0.0.1:3095/app/help?token=$T"
```

仅按帮助使用 `/app/device`、`/app/location`、`/app/sensors`、`/app/sensor`、`/app/torch`、`/app/vibrate`、`/app/readfile`、`/app/export` 与 `/app/storage/*`。限用户授权的动作与文件范围。不要借桥调用已退役的手机操作接口，不用 `/exec` 或其他通道绕过拒绝。

## 共享存储按需挂载

- **基础模式（默认）**：容器仅挂载 `/sdcard/Download/DSHA`（与 `/storage/emulated/0/Download/DSHA`、软链 `/root/内部存储`）及工作区 `/root/workspaces`。未挂载完整存储前，`/mnt/手机存储` 为只读空目录守卫，禁止向其中误写文件。
- **按需挂载（独立挂载点 `/mnt/手机存储`，别名 `/mnt/sdcard`）**：需要读取或修改相册、下载、文档等其他手机共享目录时，优先使用容器内 `dsha-storage` 命令（底层依次调用 `/confirm/submit?category=storage_mount` 与 `/app/storage/execute`）：
  - `dsha-storage status`（`/app/storage/status`）：查询真实挂载状态（`BASE`/`TEMPORARY`/`GLOBAL`/`RELEASING`/`ERROR`）与 `REMAINING_SEC`。
  - `dsha-storage mount [说明原因]`（`/confirm/submit` + `/app/storage/execute`）：提交独立 `storage_mount` 审批；获批后挂载完整存储至 `/mnt/手机存储`，单次有效 **10 分钟**（单调时钟计时，不自动续期、普通读写不刷新；即使用户选「对话授权」，后续申请免弹窗但每次仍为 10 分钟；若用户已在 APK 配置页开启「全局挂载共享存储」，直接返回 `STATE=GLOBAL`）。
  - `dsha-storage release`（`/app/storage/release`）：用完主动解除临时挂载（不影响用户手动全局开关）。
- **到期与冻结回收**：临时挂载到期立即尝试普通解挂；若仍有进程占用，进入 `RELEASING` 并每 30 秒自动重试。休眠冻结前保留 `GLOBAL` 全局挂载，自动回收 `TEMPORARY`/`RELEASING`（占用时仅对 `/mnt/手机存储` 做延迟分离）。

## 容器宿主操作与三类独立审批

- 危险命令（`danger_command`）、容器内 `nsenter` 及 8 个宿主命令包装器（`am`/`pm`/`cmd`/`input`/`screencap`/`dumpsys`/`getprop`/`logcat`，`host_exec`）、共享存储挂载（`storage_mount`）三类权限完全隔离、互不继承；特权审批缺少有效会话标识时默认拒绝。

普通通知使用手机 MCP 的 `notify`。任务通知、悬浮条、插件与确认接口由现有运行时负责。外部 Android 或 SSH 主机不属于本机桥；本机保活与 FUSE 遍历限制不套用到独立远端。
