# DSHA Native 架构、构建与自动化发版规范指南 (BUILD.md)

本文档面向 DSHA (KernelSU / Magisk 原生 Linux chroot 极速运行时) 开发者与 CI 自动化流水线，明确规定代码提交规范、本地打包流程、以及 GitHub Actions（`.yml` 工作流）的发版机制。

当前模块版本为 `0.4.1-u2`，`versionCode=172`。基准 `rootfs.tar.gz` 约 673.06 MiB。Lite 保留八个基础控制脚本，热更 Mobile Lite `1.0.16` 和 3081 原生局域网登录适配，不含 rootfs。配套 APK 为 `0.3.0-rc.1-u2`（`versionCode=164`）。

---

## 一、 分支架构与职责分工契约

DSHA 采用清晰的职责隔离架构，杜绝在单个分支内混合不同平台的源码与庞大资产：

| 分支名称 | 定位与职责 | 产出物 |
| :--- | :--- | :--- |
| **`magisk-apk`** | **Android 前端客户端源码** (Java 17, minSdk 31, 纯 64 位)<br>承载 WebView UI (`:3080`)、3095 硬件能力桥 (`HttpShellService`)、PTY 终端会话连接器，包体约 25MB。 | `DSHA-FR <版本>.apk` |
| **`dsh-magisk`** | **Linux 底座与模块源码**<br>包含控制脚本（`scripts/`）、模块安装器（`customize.sh` / `customize.lite.sh`）、Full 共享层叠（`rootfs-overlay/`）与 Lite 显式容器载荷（`lite-update/`）。 | `dsha_ksu_native_lite.zip`（八个基础控制脚本，无 rootfs）<br>`dsha_ksu_native_full.zip` |
| **`dsha-for-root.x`** | **统一发版调度分支（流水线收口）**<br>本分支不存放任何业务源码，专职管理 GitHub Actions 联合总装流水线（`.github/workflows/package-*.yml`）。 | 自动拉取上述两分支源码，联合打包并发布 GitHub Releases |

---

## 二、 代码提交与双轨修补规范（核心铁律）

Full 的完整文件集与 Lite 的选定更新分别维护，**代码修改与提交流程必须严格遵循以下规范**：

### 1. 容器文件维护（面向 `rootfs-overlay/` 与 `lite-update/rootfs-overlay/`）
* **规则**：Full 中需要在容器 Linux 系统（`/data/adb/dsha/rootfs/`）内新增或修改的文件，放在 `rootfs-overlay/` 对应路径下。
  - 例如修改当前移动端样式：修改 `rootfs-overlay/root/dsh-mobile-lite/lib/client.js`；
  - 例如新增局域网代理实体：放入 `rootfs-overlay/root/.dsh/dsha-lan-proxy.js`；
  - 例如修改系统解析或 hosts：放入 `rootfs-overlay/etc/resolv.conf`。
* **打包边界**：
  - **Full 完整包**：打包引擎（`tools/dynamic-rootfs-merge.sh`）会自动将 `rootfs-overlay/` 动态镜像熔铸入 `rootfs.tar.gz` 底包中；
  - **Lite 包**：不复制共享 `rootfs-overlay/`；只有明确需要热更的文件才手工按 1:1 路径放入 `lite-update/rootfs-overlay/`，构建时映射为包内 `rootfs-overlay/`；
  - **红线约束**：**严禁在安装脚本中针对具体业务文件名进行硬编码！** 不得将 Full 的共享文件集默认重复分发到 Lite。

### 2. 基础控制脚本维护（面向 `scripts/` 与 `magisk-module/scripts/`）
* **范围**：`start.sh`、`stop.sh`、`status.sh`、`term.sh`、`lan-proxy.sh`、`idle-freezer.sh`、`block-guard.sh`、`storage-guard.sh`，共八个。
* **规则**：
  - 顶层 `scripts/` 中上述八个文件是唯一编辑源；`magisk-module/scripts/` 是生成的打包镜像，不手工双写；
  - 修改后执行 `python3 -B tools/sync-terminal-guard.py`，同步模块镜像及从 `start.sh` 模板提取的守卫 overlay；`rootfs-overlay/root/dsh-confirm.sh`、守卫策略和包装器不单独维护；
  - 提交与打包前执行 `python3 -B tools/sync-terminal-guard.py --check`；该模式只读，任何镜像或生成守卫漂移都会失败。后端 CI 同时承担同步器、终端守卫、存储守卫和 FIFO 客户端回归，前端不保留生命周期脚本或确认安装资产副本；
  - 这些脚本由宿主机 Magisk/KernelSU 调度，负责运行时控制；
  - 严禁在此目录混入任何现场增量补丁；Full 与 Lite 均打包 `magisk-module/scripts/` 的全部八个基础控制脚本；
  - Lite 安装器通过物理音量键独立询问是否覆盖 `/data/adb/dsha/scripts/`，仅在用户确认后应用；基础脚本不是 `lite-update/scripts/` 中的可选载荷。

### 3. 历史补丁归档（`patches/` 与 `magisk-module/patches/`）
* **定位**：历史补丁源码暂时保留，仅供历史审计，不属于当前 Full / Lite 打包输入。
* **当前状态**为保留八个基础控制脚本和移动插件更新。安装器不扫描或执行历史现场补丁。
* **维护规则**：未来热更文件通过 `lite-update/` 显式选择；若需要新的现场迁移动作，须另行设计，不得恢复默认执行历史补丁的规则。

---

## 三、 GitHub Actions 工作流文件规范（`.yml`）

流水线集中在 `dsha-for-root.x` 分支的 `.github/workflows/` 目录下，严格区分**全量发版**与**轻量发版**：

### 1. 全量发版流水线：`.github/workflows/package-all.yml`
* **定位**：对外交付的**全家桶正式大版本**。
* **交付产物（三大件齐全）**：
  1. `DSHA-FR <版本>.apk`（Android 前端安装包）
  2. `dsha_ksu_native_full.zip`（全内置完整刷机模块，含底包）
   3. `dsha_ksu_native_lite.zip`（八个基础控制脚本和选定的容器更新）
  4. 对应的 SHA-256 校验和文件。
* **触发标签（Tags）规则**：
  ```yaml
  tags:
    - "v*"
    - "dsha-for-root*"
    - "1.*"
    - "0.*"
    - "!*lite*"
    - "!*Lite*"
  ```
* **核心红线**：
  - **全量打包必须同时生成 Lite 增量包**（方便大版本同步提供补丁更新）；
  - **凡是标签包含 `lite` 或 `Lite`，本工作流必须绝对避让并禁止运行！**

### 2. 轻量发版流水线：`.github/workflows/package-lite.yml`
* **定位**：快速迭代修复、补丁升级的**极速发布通道**。
* **交付产物（两件套）**：
  1. `DSHA-FR <版本>.apk`（Android 前端安装包）
   2. `dsha_ksu_native_lite.zip`（八个基础控制脚本和选定的容器更新）
  3. 对应的 SHA-256 校验和文件。
* **触发标签（Tags）规则**：
  ```yaml
  tags:
    - "*lite*"
    - "*Lite*"
  ```
* **核心红线**：
  - **轻量打包严禁编译 Full 完整包，严禁下载约 673.06 MiB 的基准底包！**
  - 构建产物只保留 APK + Lite，实现秒级编译与极速交付。

---

## 四、Lite 更新器行为

Lite 包含 `META-INF/`、`module.prop`、`customize.sh`（来自 `customize.lite.sh`）、`service.sh`、`action.sh`、`uninstall.sh` 和来自 `magisk-module/scripts/` 的全部八个基础控制脚本。额外容器热更载荷仅来自 `lite-update/rootfs-overlay/`，占位 `.gitkeep` 不进入包内；不复制 Full 的共享 `rootfs-overlay/`。

第 1 步确认容器更新，第 2 步独立询问是否覆盖 `/data/adb/dsha/scripts/`。每步按音量 - 或超时均跳过该步。`lite-update/coordinated-update.list` 声明跨层协同文件：原生 LAN 迁移和设备指南分片需要两步都确认；否则这些协同文件保留原版，其他已确认的插件/独立脚本更新照常应用。构建拒绝缺失或不安全的声明路径，安装器不硬编码业务文件名。Lite 不携带底包，不执行历史现场补丁。

使用 `node --test tools/test-device-guide.mjs` 校验手机 MCP 配置回退。在装有 DSH 的测试环境将 `DSH_INSTALL_DIR` 设为 CLI 包目录，还会用隔离的官方服务与模拟 stdio 端点检查技能、工作区规则及工具作用域，不连接真实手机桥。

3081 保持 wildcard 监听；宿主运行时补丁使用独立 provider 和公开的 WebServer 钩子提供当前 LAN 公告/来源检查，不改官方核心。原生 Token/Remote Cookie 验证、页面、QR 和签名凭据仍由 DSH 管理。装载新版后换网不重启 DSH；跨 IP Cookie/旧 QR 可能需重新原生配对。本机 3080/3095 不参与这次 LAN 身份替换。

## 五、 本地一键打包指令（开发者自测）

### 0. 从实机当前安装环境导出纯净脱敏底包 (export-rootfs.sh)
若在真机容器中升级了官方核心（如 `pnpm install -g @deepseek-ai/dsh@latest`）或优化了环境，可直接一键导出为通用纯净底包：
```bash
# 方式 A：导出纯净脱敏待审底包 (不等于已完成系统包精简)
bash tools/export-rootfs.sh --clean --include-smooth-stream

# 方式 B：导出底包并直接联动生成完整刷机包
bash tools/export-rootfs.sh --full

# 方式 C：整机克隆备份 (包含个人所有后装插件、会话与配置，换机专用)
bash tools/export-rootfs.sh --clone
```
* **导出边界**：脚本只读检查已安装的 DSH，将脱敏配置、依赖链接和清单写入临时导出目录及产物，不修补官方安装目录、运行插件或仓库 overlay；`--full` 另生成本地构建产物，不部署到设备；
* **解耦修复**：打包纯净底包时动态排除 `plugin-src/*`，并自动注入纯净版 `profiles/web/package.json`，确保新设备刷入后无死软链、健康自愈启动。
* **公开底包不预装 Node.js 开发工具**。`--clean` 排除 Node 头文件、调试脚本、全局 TypeScript、esbuild、独立 node-gyp、n 和 Corepack。保留 Node、插件管理所需的 npm / pnpm 及其内部依赖，保留 smooth-stream。不要通过 overlay 把开发工具加回成品。
* **公开精简版必须另行验收**。`--clean` 不会自动裁掉本机后装的 FFmpeg、Tesseract OCR、aapt 及专用依赖。按 [导出指南的精简规则与步骤](docs/HOW_TO_UPDATE_ROOTFS.md#四公开精简版的固定规则与步骤) 完成离线裁剪、包登记同步、依赖检查和运行验证后，才可交付或作为 Full 输入。不要用 `--full` 跳过这一过程。Full 打包默认获取 `0.3.0-alpha.1-rootfs`，并在 overlay 合成前强制校验 SHA-256。自定义 tag 必须同时设置其校验值。

在 `dsh-magisk` 分支根目录下，执行 `scripts/build-module.sh`：

### 1. 单独打包 Lite 更新器
```bash
bash scripts/build-module.sh --lite
```
* 产物：`dist/dsha_ksu_native_lite.zip`；
* 固定携带八个基础控制脚本，确认后才覆盖。容器更新由 `lite-update/rootfs-overlay/` 显式选择，不复制共享 overlay 或历史现场补丁，不携带 rootfs。

### 2. 打包全内置完整包 (Full)
```bash
bash scripts/build-module.sh full
```
* 产物：`dist/dsha_ksu_native_full.zip`；
* 特性：自动检测本地 `rootfs.tar.gz`（若无则自动拉取基准底包），调用 `dynamic-rootfs-merge.sh` 将 `rootfs-overlay/` 深度熔铸入底包。
* Full 和 Lite 均将 Mobile Lite `1.0.15` 更新为 `1.0.16`。两处均保留 `vendor/typescript/` 中的私有解析库、许可与第三方声明。可在插件目录运行 `npm run test:distribution` 验证离线安装、缺失降级与恢复。全局 TypeScript 仍由精简规则排除。
* Full 和 Lite 同步 Smooth Stream `0.12.5`（干净发行文件）、QuickChat Gesture `1.0.4` 和设备指南 `0.1.23`（含三份随包技能）。备用引导通过 `NODE_PATH` 使用 DSH 自带的消息工厂。`/root/.dsh/` 下三个插件管理工具（`plugin-lifecycle.py`、`plugin-manager.py`、`register-builtin-plugins.py`）及包含 smooth-stream 的六项 builtin 清单保持与基准底包对齐，其中 `plugin-manager.py` 覆盖为支持 npm pack 官方兼容导出与本终端依赖打包的新版本。发布前仍须核对合成结果与来源。
* 权限处理：合成归档逐路径保留原底包 uid/gid/mode；ZIP 外层 overlay 附带权限清单，安装时恢复特殊权限位。Full 包不运行额外的内容验收器。
* Full 使用基准底包中的 DSH `0.3.0-rc.1`，并通过 `rootfs-overlay/root/dsh-smooth-stream` 将内置 smooth-stream 从 `0.12.4` 覆盖升级为 `0.12.5`（附 `dsh-smooth-stream-installed` 标记，保留基准底包中的 `node_modules/@deepseek-ai/schemastery` 软链）；Full 包构建不运行全包内容校验器。

### 3. 本地模拟流水线总装 (在 `dsha-for-root.x` 分支)
```bash
bash scripts/package-all.sh
```
* 同时检出 `magisk-apk` 与 `dsh-magisk`，并在 `dist/` 下总装输出三大产物及校验和。

---

## 六、 发版操作标准指南 (SOP)

当代码通过验证，需要正式发布时：

1. **发布常规正式版本（产出 APK + Full + Lite 三大件）**：
   ```bash
   git tag 0.3.0-rc.1-u2
   git push origin 0.3.0-rc.1-u2
   ```
   👉 触发 `package-all.yml`，自动构建三大交付物并同步发布至 Release。

2. **发布轻量补丁版本（产出 APK + Lite 两件套）**：
   ```bash
   git tag 0.3.0-rc.1-u2-lite
   git push origin 0.3.0-rc.1-u2-lite
   ```
   👉 触发 `package-lite.yml`，仅构建 APK + Lite 模块，绝不编译 Full 包。
