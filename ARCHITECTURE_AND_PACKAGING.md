# DSHA Magisk 原生模块工程架构与打包发布完全手册

> **致未来的维护者 / AI 协同 Agent（核心必读）**：  
> 本工程是 **DSHA 原生 Linux (KernelSU / Magisk) 核心运行环境**。  
> 请务必完整阅读本手册！特别注意第三部分的**【核心开发铁律：双轨修补原则】**。今后无论新增、修改任何代码或功能，必须严格遵守该规范！

---

## 一、 核心架构设计：反射式动态镜像层（Reflection-Based Overlay）

为了彻底摆脱“每次加新文件、改新插件都要改构建脚本”的硬编码维护窘境，本项目引入了**「文件系统反射式动态层叠引擎（Convention Over Configuration）」**。

### 1. 目录规范与职责分工

```text
dsh-magisk 分支仓库根目录
├── .github/workflows/
│   └── magisk-module-build.yml       # 通用持续集成流水线 (CI/CD: 同时产出 Full 包与 Lite 包)
├── magisk-module/                    # Magisk / KernelSU 模块本体
│   ├── META-INF/                     # 刷机脚本入口
│   ├── module.prop                   # 模块元数据 (版本号、名称、描述)
│   ├── customize.sh                  # Full 包完整安装器 (含底包解压与音量键覆盖确认)
│   ├── customize.lite.sh             # Lite 容器更新与基础脚本覆盖分别确认
│   ├── service.sh                    # 开机守护 (幽灵进程解除限制)
│   ├── action.sh / uninstall.sh      # 操作按钮与卸载清理
│   ├── patches/                      # 历史现场迁移脚本，仅供审计，不打包
│   └── scripts/                      # Full / Lite 的全部七个基础控制脚本，不放现场补丁
│       ├── start.sh                  # 服务启动与挂载
│       ├── stop.sh                   # 服务停止；--umount 显式卸载挂载
│       ├── status.sh                 # 状态与 Token 探针
│       ├── term.sh                   # 进入纯 Root 终端
│       ├── lan-proxy.sh              # 局域网代理
│       ├── idle-freezer.sh           # 闲置休眠控制
│       └── block-guard.sh            # 块设备隔离控制
├── lite-update/                      # Lite 容器热更，载荷清单见 lite-update/README.md
│   ├── scripts/                      # 占位目录，不作为基础脚本打包来源
│   └── rootfs-overlay/               # 手工选择需要热更的容器文件，保持 1:1 路径
├── rootfs-overlay/                   # 👈 【Full底包直接装入层】：1:1 反射式动态镜像层
│   └── root/
│       ├── dsh-mobile-lite/          # 当前移动端轻量界面
│       ├── dsh-quickchat-gesture/    # QuickChat 手势插件
│       ├── .dsh/                    # 注册、自愈、生命周期与迁移工具
│       └── dsha-device-shell-guide/  # 设备 Shell 原生指令提示插件
├── scripts/
│   ├── build-module.sh               # 本地打包脚本 (支持默认 Full 与 --lite 独立打包)
│   └── publish-rootfs-asset.sh       # 底包 Release 发布与分支同步脚本
└── tools/
    └── dynamic-rootfs-merge.sh       # 👈 通用动态镜像层叠合成引擎
```

---

## 二、 动态合成引擎的工作原理 (`tools/dynamic-rootfs-merge.sh`)

引擎只做通用的 1:1 递归镜像映射与语法安全断言，**内部零硬编码业务文件名**：

1. **原料解压**：读取基准底包（本地候选或 Release 下载；当前默认标签见 `scripts/build-module.sh` 的 `ROOTFS_TAG`，不是仓库内的 `rootfs/` 目录）；
2. **通用物理净化**：自动清理旧系统遗留标记、缓存与失效补丁；
3. **动态反射镜像叠加**：
   - 遍历 `rootfs-overlay/` 下的所有文件与目录，**1:1 精准覆盖**到目标系统同名路径；
   - **自动注册立牌**：检测到 `/root/dsha-*` 实体，自动创建 `/root/dsha-*-installed` 凭证；
   - **软链自动对齐**：自动在 Web Profile 和全局 `node_modules` 下补齐软链接；
   - **语法安全卫士**：自动对所有插件的 `lib/*.js` 执行 `node --check` 语法断言，带毒代码立即中断并掐断打包；
4. **生成产物**：重新压制输出全新的纯净 `rootfs.tar.gz`。

该合成流程作用于离线解包目录。实机导出器 `tools/export-rootfs.sh` 只读检查已安装 DSH，脱敏变更仅进入临时目录和导出产物，不改官方运行环境、运行插件或仓库 overlay。

---

## 三、 【核心开发铁律】：双轨修补原则（重要！必须严格遵守）

Full 的容器完整文件集与 Lite 的显式容器热更载荷分别维护。共享 `rootfs-overlay/` 仅作为 Full 输入；`magisk-module/scripts/` 的全部七个基础控制脚本同时进入 Full 与 Lite。Lite 的额外容器更新只读取 `lite-update/rootfs-overlay/` 中手工选择的文件。现行规则以 [BUILD.md](./BUILD.md) 为准。

### 🎯 为什么要双轨？
* **新用户 / 完整刷机用户（Full 包）**：使用完整模块包，容器代码**在打包时直接装入底包**，并附带全部宿主基础控制脚本；
* **已有环境的 Lite 更新**包含七个基础控制脚本和单独选定的移动插件更新，分别确认后覆盖，不携带完整底包。

---

### 📝 双轨编写标准操作指引：

#### 轨道 1：写能够“在打包时直接装进去”的代码（面向 Full 包）
- **存放位置**：`rootfs-overlay/`
- **规则**：保持与系统真实路径 1:1 对应。
  - 例如修改前端样式：直接修改 `rootfs-overlay/root/dsh-mobile-lite/lib/client.js`；
  - 例如修改系统 hosts：直接放入 `rootfs-overlay/etc/hosts`；
- **效果**：云端流水线编译 Full 包时，引擎会自动把这些文件熔铸到底包原位置中，全新刷机者开箱即带。

#### 轨道 2：选择本次需要分发的热更文件（面向 Lite 包）
- **容器文件**：放入 `lite-update/rootfs-overlay/`，保持容器路径 1:1 对应；构建后为包内 `rootfs-overlay/`，确认后复制到 `/data/adb/dsha/rootfs/`。
- **宿主基础脚本**：始终从 `magisk-module/scripts/` 打包全部七个脚本，用户确认后覆盖 `/data/adb/dsha/scripts/`；基础脚本不是 `lite-update/scripts/` 中的可选载荷。
- **当前容器载荷**包含 `root/.dsh/` 下的 LAN 透明代理、地址选择助手、宿主运行时与声明式 patch；以及设备指南 `0.1.23`（含三份随包技能）、QuickChat Gesture `1.0.4`、Mobile Lite `1.0.15`（含私有 TypeScript 解析库）。占位文件不打包。
- **历史边界**为 `patches/` 与 `magisk-module/patches/` 仅供审计，Lite 不扫描或执行这些历史补丁。插件内部的 `patches/` 由插件按需调用。

---

## 四、 Lite 热更新包刷入时的按载荷交互机制

用户在 KernelSU / APatch / Magisk 刷入 `dsha_ksu_native_lite.zip` 时，包内 `customize.sh` 来自 `customize.lite.sh`。包内还包含 `META-INF/`、`module.prop`、`service.sh`、`action.sh`、`uninstall.sh` 和全部七个基础控制脚本。

1. **容器文件更新**：仅当包内存在 `rootfs-overlay/` 载荷时，询问是否应用；音量 + 复制选定文件到已有 rootfs，音量 - 或 15 秒超时跳过。
2. **基础控制脚本更新**：独立询问是否覆盖；音量 + 将包内七个基础脚本覆盖到 `/data/adb/dsha/scripts/` 并设为 755，音量 - 或 15 秒超时跳过。

只更新容器文件时可第 1 步按音量 +、第 2 步按音量 -，但 LAN 原生登录、设备指南与配套技能的协同文件需两步都确认。`coordinated-update.list` 声明这组文件；单侧确认时保留其原版，其他已确认文件照常更新，避免协议混装。Lite 不含 rootfs，应用更新前需已有 Full 环境。

---

## 五、 本地与云端编译打包指令

### 1. 本地一键打包（执行 `scripts/build-module.sh`）
- **打包 Full 完整包**（含底包；基准 rootfs 约 673.06 MiB）：
  ```bash
  bash scripts/build-module.sh
  ```
  *(若本地无底包，按 `scripts/build-module.sh` 的 `ROOTFS_TAG` / `ROOTFS_URL` 获取基准底包并合成)*
- **打包 Lite 热更新包**（七个基础控制脚本和选定的容器更新）
  ```bash
  bash scripts/build-module.sh --lite
  ```

### 2. 云端自动化构建
每次 push 到 `dsh-magisk` 分支，GitHub Actions（`.github/workflows/magisk-module-build.yml`）会自动并发产出：
1. **`dsha_ksu_native_lite` (`dsha_ksu_native_lite.zip`)**：模块入口、全部七个基础脚本与 `lite-update/rootfs-overlay/` 中显式选择的容器载荷；
2. **`dsha_ksu_native_full` (`dsha_ksu_native_full.zip`)**：全内置完整刷机包。

当前模块版本为 `0.3.0-rc.1-u2`，`versionCode=168`。Full 共享 overlay 将移动插件更新为 Mobile Lite `1.0.15`，在插件目录内提供按需加载的私有 TypeScript 解析库。Full 和 Lite 同步 Smooth Stream `0.12.5`（干净发行文件）、QuickChat Gesture `1.0.4` 和设备指南 `0.1.23`。`/root/.dsh/` 下三个插件管理工具（`plugin-lifecycle.py`、`plugin-manager.py`、`register-builtin-plugins.py`）与包含 smooth-stream 的六项 builtin 清单保持与 `0.3.0-alpha.1-rootfs` 发布底包对齐，其中 `plugin-manager.py` 覆盖为支持 npm pack 官方兼容导出与本终端依赖打包的新版本。该工作流上传 GitHub Actions 构建产物。联合发版由 `dsha-for-root.x` 分支管理，见 [BUILD.md](./BUILD.md)。
