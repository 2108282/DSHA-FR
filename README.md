# DSHA Native (KernelSU / Magisk) 原生 Linux 运行底座与模块

本项目为 **DeepSeek Harness (DSH)** 专为 Android 12+ Root 设备打造的纯原生 Linux (chroot) 模块与底座工程。

本仓库中由 DSHA 项目作者拥有的原创代码使用 [DSHA Non-Commercial License 1.0](LICENSE)：
允许个人、学习、研究和非营利使用，**不允许商业用途**。该许可不是 OSI 认可的开源许可证。
DSH 官方运行时及其他第三方材料仍按各自原始许可证使用，详见 [第三方许可说明](THIRD_PARTY_NOTICES.md)。

Ubuntu ARM64 运行时直接部署于手机真实的 `ext4` 分区，使用原生 glibc，通过宿主控制脚本按需启停。

> **💡 架构演进与开发维护指引（核心必读）**：
> * **核心开发铁律（双轨修补原则）**：Full 完整文件集与 Lite 显式热更载荷分别维护：
>   1. **Full 文件**：容器文件按 1:1 目录放入 `rootfs-overlay/` 合成底包，宿主基础脚本来自 `magisk-module/scripts/`；
>   2. **Lite 载荷**固定保留 `magisk-module/scripts/` 的七个基础脚本，用户确认后才覆盖。`lite-update/rootfs-overlay/` 当前更新 Mobile Lite 和 3081 局域网代理。Lite 不带 rootfs、共享 overlay 或历史现场补丁。
> * 打包机制请参阅：👉 **[ARCHITECTURE_AND_PACKAGING.md](./ARCHITECTURE_AND_PACKAGING.md)**；
> * 基准底包由 `scripts/build-module.sh` 的 `ROOTFS_TAG` / `ROOTFS_URL` 选择；本地构建与发版分工见 [BUILD.md](./BUILD.md)。

---

## 一、 系统架构与关键路径

```text
dsh-magisk 分支仓库根目录
├── .github/workflows/
│   └── magisk-module-build.yml       # 通用 CI/CD 构建流水线
├── magisk-module/                    # 模块本体与安装器
│   ├── customize.sh                  # 安装入口 (含防变砖安全检查、音量键交互)
│   ├── service.sh                    # 开机守护 (幽灵进程解除限制)
│   ├── patches/                      # 历史现场迁移脚本，仅供审计，不打包
│   └── scripts/                      # Full / Lite 均保留全部七个基础控制脚本
├── lite-update/                      # Lite 容器热更，载荷清单见 lite-update/README.md
│   ├── scripts/                      # 占位目录，不作为基础脚本打包来源
│   └── rootfs-overlay/               # 手工选择需要热更的容器文件，保持 1:1 路径
├── rootfs-overlay/                   # 👈 【核心】：Full 的 1:1 反射式动态镜像层
│   └── root/
│       ├── dsh-mobile-lite/          # 当前移动端轻量界面
│       ├── dsh-quickchat-gesture/    # QuickChat 手势插件
│       ├── .dsh/                    # 插件注册、自愈与迁移工具
│       └── dsha-device-shell-guide/  # 设备 Shell 原生指令提示插件
│       # Full 新增容器文件无需逐项在 CI 声明；Lite 需另行显式选择载荷
├── scripts/
│   ├── build-module.sh               # 本地一键打包脚本
│   └── publish-rootfs-asset.sh       # 底包发布与持久化分支同步脚本
└── tools/
    └── dynamic-rootfs-merge.sh       # 👈 通用反射式底包合成引擎
```

---

## 二、 手机真实运行路径 (`/data/adb/dsha/`)

```text
/data/adb/dsha/
├── rootfs/                         # 纯原生 Ubuntu ARM64 根文件系统
│   ├── bin/ -> usr/bin
│   ├── usr/local/bin/node          # Node.js 运行时 (v24.19.0)
│   ├── usr/local/bin/dsh           # DSH 核心命令行程序
│   └── root/.dsh/.bridge_token     # 3095 设备硬件能力鉴权 Token
│
├── scripts/                        # 核心生命周期控制脚本 (可执行权限 755)
│   ├── start.sh                    # 启动服务：安全挂载、配置网络、后台拉起 Node.js DSH
│   ├── stop.sh                     # 停止服务；显式传 --umount 才卸载全部虚拟挂载
│   ├── term.sh                     # 原生终端：直接以 Root 身份登录 chroot bash 交互终端
│   └── status.sh                   # 状态探针：检测 PID、端口与当前鉴权 Token
│
└── run/                            # 运行时状态目录
    ├── dsh.pid                     # 记录后台 DSH 主进程 PID
    └── dsh-web.log                 # 软链至 rootfs/root/dsh-web.log，双端共用日志
```

---

## 三、 模块安装使用与免 Magisk 解压部署说明

当前模块版本为 `0.3.0-rc.1-u2`（`versionCode=168`）。完整部署使用 `dsha_ksu_native_full.zip`（内含全部宿主基础控制脚本与完整 Ubuntu 底包；基准 `rootfs.tar.gz` 约 673.06 MiB）。

已有 Full 环境的用户可刷入 `dsha_ksu_native_lite.zip` 更新 Smooth Stream 至 `0.12.5`、Mobile Lite 至 `1.0.15`，并将 3081 登录交回 DSH 原生配对与凭据验证。第 1 步确认容器更新，第 2 步确认基础脚本覆盖；原生 LAN 迁移和设备指南分片需要两步均按音量 +。单侧确认时，协同清单中的文件保留原版，其他已确认更新照常应用。两步超时均默认跳过。Lite 不携带 rootfs、共享 overlay 或历史现场补丁。

Full 共享 overlay 预装 Mobile Lite `1.0.15`，开启输入法保护时才加载随插件分发的 TypeScript 解析库。缺少解析库时仍可使用聊天区左右侧滑。Full 和 Lite 均包含 Smooth Stream `0.12.5`（干净发行文件，不含 `node_modules` 与开发文件）、QuickChat Gesture `1.0.4` 和设备指南 `0.1.23`。`/root/.dsh/` 下三个插件管理工具（`plugin-lifecycle.py`、`plugin-manager.py`、`register-builtin-plugins.py`）及包含 smooth-stream 的六项 builtin 清单保持与 `0.3.0-alpha.1-rootfs` 发布底包对齐，其中 `plugin-manager.py` 更新为支持 npm pack 官方兼容导出与本终端依赖打包的版本。配套 APK 为 `0.3.0-rc.1-u2`（`versionCode=164`）。

### 设备指南与手机工具按需加载

`dsh-device-shell-guide` 的常驻提示概括手机 MCP 的原生业务和界面操作两类能力，保留环境、授权、防重和本机保护规则。启动脚本通过官方 `DSH_BUNDLED_SKILL_DIR` 指向 `/root/dsha-device-shell-guide/skills`。使用默认技能根的标准模式先看到 `dsha-phone`（原生业务）、`dsha-ui`（界面操作）和 `dsha-device`（独立设备与导出）的短目录；需要时再加载正文。前两份技能分别列出 9 个原生工具（含 `intent` 的 12 种操作）和 8 个界面工具。不会改写用户或项目的技能、`AGENTS.md`、官方预设或会话交接插件。项目和用户的同名技能优先。

启动时探测已安装的 MCP 客户端配置。支持时，手机工具先展示目录和 `mcp__phone__load_tools`，首次使用可按原名一次加载多个工具，下一步才可调用，已加载定义留在当前 Agent。探测不支持、失败或超时则保留原来的全量模式。`phone_control_disabled` 仍优先；需要全量模式时可在宿主保留 `/data/adb/dsha/run/phone_tools_eager` 标记并重新启动后端。加载器不是授权机制：自定义预设若依赖 `tools.restrict()` 逐项屏蔽继承工具，请保留全量模式或使用执行守卫。APK 操作确认策略不变。

### 局域网原生登录

- APK 开启「局域网访问」，远端打开 `http://手机当前局域网IP:3081/`，在原生页面申请配对；手机主人在 DSH 设置 → 远程连接中批准。DSHA 不再生成、展示或轮换独立 LAN Token。
- 3081 保持 `0.0.0.0` 监听，但每个请求必须来自当前选定 LAN 接口并携带准确的 LAN Host；不接受移动网卡、VPN、旧 IP 或伪造 loopback Host。Host、Origin、Cookie、Set-Cookie 透传，身份始终由 DSH 原生凭据提供。
- 宿主适配层实时提供原生公告地址和 LAN 来源校验，不新增网页设置开关，不修改官方核心文件。首次装载本次升级需要启动新版 DSH；之后切换 Wi-Fi/IP 不重启 DSH，使用新地址访问即可。
- 浏览器 Cookie 和 QR 配对凭据绑定访问地址。IP 变化后可能需要重新原生登录/配对；代理重启不自行清除原生 Cookie，也不创建新身份。
- 本机 `127.0.0.1:3080`、3095 设备桥和休眠唤醒保持独立。3081 是明文 HTTP，仅用于可信局域网，不应映射到公网。

你可以根据当前设备环境，从以下两种方式中二选一：

### 3.1 方式一：使用 KernelSU / APatch / Magisk 管理器安装（标准卡刷）
适合手机已安装 root 管理器 App 的常规用户：
1. **下载或获取模块包**：将 `dsha_ksu_native_full.zip` 复制到手机存储（如 `/sdcard/Download/`）。
2. **刷入模块**：
   * 打开 KernelSU / APatch / Magisk 管理器；
   * 进入「模块」页面，点击「从本地安装」；
   * 选择 `dsha_ksu_native_full.zip`，刷入脚本（`customize.sh`）会自动就地将底包解压到 `/data/adb/dsha/rootfs` 并配置好所有控制脚本。
3. **完成状态**：
   * **刷入成功后，完全不需要重启手机！**（直接看第四节免重启使用与验证）。

---

### 3.2 方式二：不用 Magisk / KernelSU 管理器，纯命令行手动解压部署
如果你不想打开管理器刷入，或者运行在自定义 Root 环境、电脑 `adb shell` 中，只需通过命令行从模块 zip 包中直接管道解压：

在终端中切换为 root 权限（电脑执行 `adb shell su` 或手机 Termux 执行 `tsu`）：

```bash
su

# 步骤 1：创建底层物理目录
mkdir -p /data/adb/dsha/rootfs /data/adb/dsha/scripts /data/adb/dsha/run

# 步骤 2：直接从模块 zip 包中提取并解压 rootfs（流式管道，无需占用多余临时空间）
# 假设模块文件位于 /sdcard/Download/dsha_ksu_native_full.zip
unzip -p /sdcard/Download/dsha_ksu_native_full.zip rootfs.tar.gz | tar -xz -C /data/adb/dsha/rootfs

# 步骤 3：从模块包提取控制脚本并赋予可执行权限 (755)
unzip -o /sdcard/Download/dsha_ksu_native_full.zip "scripts/*" -d /tmp/dsha_tmp/
cp -rf /tmp/dsha_tmp/scripts/* /data/adb/dsha/scripts/
chmod 755 /data/adb/dsha/scripts/*.sh
rm -rf /tmp/dsha_tmp
```

解压耗时约 15~30 秒。完成后**同样无需重启手机**，环境已完全就绪！

---

### 3.3 如何停止使用或彻底卸载删除？

* **临时不使用 / 彻底释放后台开销**：
  ```bash
  su -mm -c "/data/adb/dsha/scripts/stop.sh"
  ```
  普通停止保留容器挂载；如需卸载挂载点，先退出容器终端并结束相关任务，再从 Android 宿主执行 `stop.sh --umount`。
* **彻底卸载与完全清除**：
  ```bash
  # 1. 从 Android 宿主执行；先退出容器终端并结束相关任务
  su -mm -c "/data/adb/dsha/scripts/stop.sh --umount"
  # 确认 /proc/mounts 中已无 /data/adb/dsha/rootfs 挂载后再继续

  # 2. 彻底删除运行数据与模块记录
  su -c "rm -rf /data/adb/dsha /data/adb/modules/dsha_native"
  ```
  整套 Linux 环境和脚本即被物理抹除，系统 100% 恢复如初，无残留文件。

---

## 四、 免重启手机直接使用与功能测试指南

由于本模块遵循按需拉起（On-demand）原则，不修改 Android 系统只读分区（Systemless），所有挂载与服务均由控制脚本独立按需接管，因此**安装完成后不需要重启手机**，即可直接在终端中验证全部功能：

### 步骤 1：验证控制脚本与权限就绪
在终端（Termux 或电脑 `adb shell`）执行：
```bash
su
ls -la /data/adb/dsha/scripts/
```
确认输出中 `start.sh`、`stop.sh`、`term.sh`、`status.sh` 四个脚本均存在且权限为 `rwxr-xr-x` (755)。

---

### 步骤 2：启动原生 DSH Web 服务并获取 Token
使用 `su -mm`（必须带 `-mm` 标志，强制挂入 Android 全局挂载命名空间）执行：
```bash
su -mm -c "/data/adb/dsha/scripts/start.sh 3080"
```
正常启动后，终端输出形如：
```text
STATUS:STARTED PID:12345 PORT:3080
BRIDGE_TOKEN:xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx
==========================================================
进入 Web 鉴权链接 (直接在手机浏览器打开):
http://127.0.0.1:3080/?token=xxxxxxxxxxxxxxxxxxxxxxxxxxxx
==========================================================
```

---

### 步骤 3：进入 WebUI 交互与对话
1. **浏览器直接访问**：
   复制终端输出中的 `http://127.0.0.1:3080/?token=...` 链接，直接在手机浏览器（Chrome / Via / Edge 等）粘贴打开，秒级进入 DSH Web 交互界面！
2. **配合前端 APK 访问**：
   若安装了 `DSHA-FR` (即 `magisk-apk` 分支构建的轻量前端外壳)，打开 App 点击「进入对话」，前端会自动探测后台守护进程并秒级载入。

---

### 步骤 4：进入原生 chroot 交互终端测试与安全防砖核验
```bash
su -mm -c "/data/adb/dsha/scripts/term.sh"
```
成功登录纯正 Ubuntu Root 终端后，依次输入：
```bash
# 1. 确认当前为原生物理 Root 身份
id
# 应显示: uid=0(root) gid=0(root) groups=0(root)

# 2. 确认 Node.js 与包管理工具链
node -v   # 显示 v24.19.0
pnpm -v   # 显示版本号

# 3. 验证物理块设备屏蔽（关键防砖测试）
ls -la /dev/block
# 目录应为空！由只读 tmpfs 覆盖屏蔽，彻底杜绝误写物理闪存分区导致的变砖风险

# 4. 验证网络与 DNS 解析连通性
curl -I https://www.baidu.com
# 能够正常解析并返回 HTTP 状态

# 退出容器终端
exit
```

---

### 步骤 5：状态检测与停止服务
```bash
# 查看当前运行状态
su -mm -c "/data/adb/dsha/scripts/status.sh"
# 输出: STATUS:RUNNING PID:12345 URL:http://...

# 普通停止服务（保留容器挂载）
su -mm -c "/data/adb/dsha/scripts/stop.sh"
# 输出: STATUS:STOPPED

# 再次确认状态
su -mm -c "/data/adb/dsha/scripts/status.sh"
# 输出: STATUS:STOPPED
```

---

### 步骤 6：需要时显式卸载并核验挂载残留
先退出容器终端并结束相关任务，再在 Android 宿主终端执行：
```bash
su -mm -c "/data/adb/dsha/scripts/stop.sh --umount"
su -c "grep '/data/adb/dsha/rootfs' /proc/mounts"
```
**核验无输出后才表示这些容器挂载已解绑**；若仍有输出，先排查残留挂载，不要删除运行目录。普通 `stop.sh` 不承诺卸载所有挂载点。
