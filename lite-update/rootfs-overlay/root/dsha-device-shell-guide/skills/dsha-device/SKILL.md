---
name: dsha-device
description: 本机设备信息、定位、传感器、手电筒、振动、文件读写导出、共享存储按需挂载（/mnt/手机存储）及容器宿主操作说明。不是 App 操作或远程设备。
---

只在这些设备、导出、宿主或共享存储挂载任务确有需要时查询本机运行时桥帮助。凭据只在本机使用，不输出凭据或含凭据的 URL。

```sh
T=$(cat /root/.dsh/.bridge_token) && test -n "$T" && curl -fsS "http://127.0.0.1:3095/app/help?token=$T"
```

仅按帮助使用 `/app/device`、`/app/location`、`/app/sensors`、`/app/sensor`、`/app/torch`、`/app/vibrate`、`/app/readfile`、`/app/export` 与 `/app/storage/*`。限用户授权的动作与文件范围。不要借桥调用已退役的手机操作接口，不用 `/exec` 或其他通道绕过拒绝。

## 容器外部操作、存储按需挂载与命令审批
- **基础模式（默认）**：容器仅挂载 `/sdcard/Download/DSHA`（与 `/storage/emulated/0/Download/DSHA`、软链 `/root/内部存储`）及工作区 `/root/workspaces`。未挂载完整存储前，`/mnt/手机存储` 为只读空目录守卫，禁止向其中误写文件。
- **按需挂载（独立挂载点 `/mnt/手机存储`，别名 `/mnt/sdcard`）**：需要读取、修改、删除容器外部共享目录时，优先使用容器内 `dsha-storage` 命令（底层依次调用 `/confirm/submit?category=storage_mount` 与 `/app/storage/execute`），挂载后直接读写 `/mnt/手机存储`：
  - `dsha-storage status`（`/app/storage/status`）：查询真实挂载状态（`BASE`/`TEMPORARY`/`GLOBAL`/`RELEASING`/`ERROR`）与 `REMAINING_SEC`。`BASE_READY=0` 表示下载目录绑定未就绪，不向同名目录写入。
  - `dsha-storage mount [说明原因]`（`/confirm/submit` + `/app/storage/execute`）：提交独立 `storage_mount` 审批；获批后挂载完整存储至 `/mnt/手机存储`，有效 10 分钟（到期自动卸载，需重新申请挂载；若用户已开启常驻挂载则直接返回 `STATE=GLOBAL`）。
  - `dsha-storage release`（`/app/storage/release`）：用完主动解除临时挂载（不影响常驻挂载开关）。
- 临时挂载期间整个容器可见；`RELEASING` 表示尚未完成回收。响应丢失由客户端按原请求回查，区分未执行、已完成和结果未知；不重新执行。
- 访问宿主根目录使用 `nsenter` 命令，按需提交 `host_exec` 审批。
- 容器对外为受限Root模式时，访问外部命令会受到限制，外部操作命令会通过3095交给外部APK审核代为执行，如果遇到被秒拒绝的命令，说明可能被禁止使用。
- 危险命令（`danger_command`）、宿主操作（`host_exec`）、共享存储挂载（`storage_mount`）触发审批时等待结果；被拒绝、过期、缺少有效来源或协议不兼容即停止，不重复执行、不换通道绕过。
