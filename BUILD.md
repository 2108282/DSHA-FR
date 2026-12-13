# DSHA Native 架构、构建与自动化发版规范指南 (BUILD.md)

本文档面向 DSHA (KernelSU / Magisk 原生 Linux chroot 极速运行时) 开发者与 CI 自动化流水线，明确规定代码提交规范、本地打包流程、以及 GitHub Actions（`.yml` 工作流）的发版机制。

---

## 一、 分支架构与职责分工契约

DSHA 采用清晰的职责隔离架构，杜绝在单个分支内混合不同平台的源码与庞大资产：

| 分支名称 | 定位与职责 | 产出物 |
| :--- | :--- | :--- |
| **`magisk-apk`** | **Android 前端客户端源码** (Java 17, minSdk 31, 纯 64 位)<br>承载 WebView UI (`:3080`)、3095 硬件能力桥 (`HttpShellService`)、PTY 终端会话连接器，包体约 25MB。 | `DSHA-FR <版本>.apk` |
| **`dsh-magisk`** | **Linux 底座与模块源码**<br>包含控制脚本（`scripts/`）、模块安装器（`customize.sh` / `customize.lite.sh`）、Full 层叠（`rootfs-overlay/`）与独立 Lite 容器更新载荷（`lite-update/`）。 | `dsha_ksu_native_lite.zip`（七个基础控制脚本，无 rootfs）<br>`dsha_ksu_native_full.zip` |
| **`dsha-for-root.x`** | **统一发版调度分支（流水线收口）**<br>本分支不存放任何业务源码，专职管理 GitHub Actions 联合总装流水线（`.github/workflows/package-*.yml`）。 | 自动拉取上述两分支源码，联合打包并发布 GitHub Releases |

---

## 二、 代码提交与双轨修补规范（核心铁律）

本轮模块版本为 `0.3.0-rc.1-u1`（`versionCode=167`），前端 APK 更新为 `0.3.0-rc.1-u1`（`versionCode=163`）。已纳入 `0.3.0-alpha.1-rootfs` 的历史热更新不再下发；Lite 保留安装器、模块元数据、生命周期入口及 `magisk-module/scripts/` 全部七个基础脚本，当前无容器热更载荷，不携带 rootfs。后续更新按以下规则维护：

### 1. 通用增量文件维护（面向 `rootfs-overlay/`）
* **规则**：Full 包需要在容器 Linux 系统（`/data/adb/dsha/rootfs/`）内新增或修改的文件，放在 `rootfs-overlay/` 对应路径下；Lite 更新另行显式选择载荷。
  - 例如修改移动端样式：修改 `rootfs-overlay/root/dsh-mobile-lite/lib/client.js`；
  - 例如新增局域网代理实体：放入 `rootfs-overlay/root/.dsh/dsha-lan-proxy.js`；
  - 例如修改系统解析或 hosts：放入 `rootfs-overlay/etc/resolv.conf`。
* **Full 层叠机制与 Lite 隔离**：
  - **Full 完整包**：打包引擎（`tools/dynamic-rootfs-merge.sh`）会自动将 `rootfs-overlay/` 动态镜像熔铸入 `rootfs.tar.gz` 底包中；
  - **Lite 增量包**：不打包共享 `rootfs-overlay/`；仅从 `lite-update/rootfs-overlay/` 收集明确选定的容器更新。当前目录只有占位文件，无实际载荷。
  - **红线约束**：**严禁在安装脚本中针对具体业务文件名进行硬编码！** 后续 Lite 容器变更使用独立 `lite-update/rootfs-overlay/` 镜像通道，避免重复应用底包已有内容。

### 2. 七个基础控制脚本维护（面向 `scripts/` 与 `magisk-module/scripts/`）
* **范围**：`start.sh`、`stop.sh`、`status.sh`、`term.sh`、`lan-proxy.sh`、`idle-freezer.sh`、`block-guard.sh`。
* **规则**：
  - 这七个脚本由宿主机 Magisk/KernelSU 调度，负责运行时控制；
  - 严禁在此目录混入任何增量补丁；Full 与 Lite 均打包 `magisk-module/scripts/` 全部七个基础脚本；
  - Lite 安装器独立询问是否覆盖 `/data/adb/dsha/scripts/`，仅在用户确认后应用，拒绝或超时跳过；基础脚本不是 `lite-update/scripts/` 中的可选载荷。

### 3. 历史现场补丁清理与 Lite 容器更新边界
* 已纳入底包的历史 `patches/` 内容不再随本轮 Lite 分发，也不把共享 `magisk-module/patches/` 作为 Lite 输入。
* 当前 `lite-update/rootfs-overlay/` 只有占位文件；无容器载荷时不改写 rootfs，基础脚本覆盖仍独立询问用户。
* Lite 不含 rootfs，不能把旧容器升级为新底包；需要完整 `0.3.0-alpha.1-rootfs` 环境时使用 Full 模块。

---

## 三、 GitHub Actions 工作流文件规范（`.yml`）

流水线集中在 `dsha-for-root.x` 分支的 `.github/workflows/` 目录下，严格区分**全量发版**与**轻量发版**：

### 1. 全量发版流水线：`.github/workflows/package-all.yml`
* **定位**：对外交付的**全家桶正式大版本**。
* **交付产物（三大件齐全）**：
  1. `DSHA-FR 0.3.0-rc.1-u1.apk`（Android 前端安装包，版本读取源码 `versionName`）
  2. `dsha_ksu_native_full.zip`（全内置完整刷机模块，含底包）
  3. `dsha_ksu_native_lite.zip`（含七个基础脚本，本轮无容器热更载荷）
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
  1. `DSHA-FR 0.3.0-rc.1-u1.apk`（Android 前端安装包，与全量通道相同）
  2. `dsha_ksu_native_lite.zip`（含七个基础脚本，本轮无容器热更载荷）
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

## 四、 本地一键打包指令（开发者自测）

### 0. 从实机当前安装环境导出纯净脱敏底包 (export-rootfs.sh)
若在真机容器中升级了官方核心（如 `pnpm install -g @deepseek-ai/dsh@latest`）或优化了环境，可直接一键导出为通用纯净底包：
```bash
# 方式 A：仅导出纯净脱敏底包 (自动排除后装插件与私密数据，动态修复 package.json 依赖)
bash tools/export-rootfs.sh --clean --include-smooth-stream

# 方式 B：导出底包并直接联动生成完整刷机包
bash tools/export-rootfs.sh --full

# 方式 C：整机克隆备份 (包含个人所有后装插件、会话与配置，换机专用)
bash tools/export-rootfs.sh --clone
```
* **零破坏承诺**：当前运行的系统文件 100% 保持现状，不修改、不删除任何本地原文件；
* **解耦修复**：打包纯净底包时动态排除 `plugin-src/*`，并自动注入纯净版 `profiles/web/package.json`，确保新设备刷入后无死软链、健康自愈启动。
* 公开底包排除 Node.js 开发头文件、独立编译和调试工具，保留 Node、npm、pnpm 及其生产依赖。按后端导出指南离线精简并验收后再替换 Release 资产。
* **底包发布源**：底包统一发布与托管在 Release [`0.3.0-alpha.1-rootfs`](https://github.com/2108282/DSHA-FR/releases/tag/0.3.0-alpha.1-rootfs)。
* **默认底包校验**：`rootfs.tar.gz` 大小为 `705753800` 字节，SHA256 为 `cda89e46ecb71212d74d25e595ca1015aaf97b0ddeee66e9685c0e95192a70c4`。全量流水线下载后立即核验 SHA256；模块构建脚本也会校验底包。

在 `dsh-magisk` 分支根目录下，执行 `scripts/build-module.sh`：

### 1. 单独打包极速热更新包 (Lite)
```bash
bash scripts/build-module.sh --lite
```
* 产物：`dist/dsha_ksu_native_lite.zip`；
* 特性：从 `magisk-module/scripts/` 固定打包全部七个基础脚本，确认后才覆盖；额外容器更新仅从 `lite-update/rootfs-overlay/` 显式选择，本轮为空。不打包共享 overlay、历史 patches 或 rootfs。

### 2. 打包全内置完整包 (Full)
```bash
bash scripts/build-module.sh full
```
* 产物：`dist/dsha_ksu_native_full.zip`；
* 特性：自动检测本地 `rootfs.tar.gz`（若无则自动拉取基准底包），调用 `dynamic-rootfs-merge.sh` 将 `rootfs-overlay/` 深度熔铸入底包。
* 本次 Full 的共享 overlay 已按 `0.3.0-alpha.1-rootfs` 发布底包同步移动端 `1.0.14`、设备指南 `0.1.19`、三个插件管理工具（`plugin-lifecycle.py`、`plugin-manager.py`、`register-builtin-plugins.py`）及包含 smooth-stream 的六项 builtin 清单，修复旧 overlay 在合成时回退这些组件的问题。

### 3. 本地模拟流水线总装 (在 `dsha-for-root.x` 分支)
```bash
bash scripts/package-all.sh
```
* 同时检出 `magisk-apk` 与 `dsh-magisk`，并在 `dist/` 下总装输出三大产物及校验和。
* 总装默认版本为 `0.3.0-rc.1-u1`；APK 文件名和校验和文件名始终从 `magisk-apk` 的 `app/build.gradle` 读取唯一 `versionName`，本轮为 `DSHA-FR 0.3.0-rc.1-u1.apk`，不随 Release Tag 的 `-lite` 分流后缀变化。
* 默认使用 `0.3.0-alpha.1-rootfs` 及上述 SHA256；切换底包时，必须同时设置 `ROOTFS_TAG` 和对应的 `ROOTFS_SHA256`。GitHub Actions 手动触发使用对应的 `rootfs_tag` / `rootfs_sha256` 输入；默认 tag 的 SHA256 可留空。

---

## 五、 发版操作标准指南 (SOP)

当代码通过验证，需要正式发布时：

1. **发布常规正式版本（产出 APK + Full + Lite 三大件）**：
   ```bash
   git tag 0.3.0-rc.1-u1
   git push origin 0.3.0-rc.1-u1
   ```
   👉 触发 `package-all.yml`，自动构建三大交付物并同步发布至 Release。

2. **发布轻量补丁版本（产出 APK + Lite 两件套）**：
   ```bash
   git tag 0.3.0-rc.1-u1-lite
   git push origin 0.3.0-rc.1-u1-lite
   ```
   👉 触发 `package-lite.yml`，仅构建 APK + Lite 模块，绝不编译 Full 包。
