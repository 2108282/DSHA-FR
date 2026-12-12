# DSHA Native 架构、构建与自动化发版规范指南 (BUILD.md)

本文档面向 DSHA (KernelSU / Magisk 原生 Linux chroot 极速运行时) 开发者与 CI 自动化流水线，明确规定代码提交规范、本地打包流程、以及 GitHub Actions（`.yml` 工作流）的发版机制。

---

## 一、 分支架构与职责分工契约

DSHA 采用清晰的职责隔离架构，杜绝在单个分支内混合不同平台的源码与庞大资产：

| 分支名称 | 定位与职责 | 产出物 |
| :--- | :--- | :--- |
| **`magisk-apk`** | **Android 前端客户端源码** (Java 17, minSdk 31, 纯 64 位)<br>承载 WebView UI (`:3080`)、3095 硬件能力桥 (`HttpShellService`)、PTY 终端会话连接器，包体约 25MB。 | `DSHA-FR <版本>.apk` |
| **`dsh-magisk`** | **Linux 底座与模块源码**<br>包含控制脚本（`scripts/`）、模块安装器（`customize.sh` / `customize.lite.sh`）、通用增量层叠（`rootfs-overlay/`）。 | `dsha_ksu_native_lite.zip`（基础脚本 + overlay 更新器）<br>`dsha_ksu_native_full.zip` (~200MB) |
| **`dsha-for-root.x`** | **统一发版调度分支（流水线收口）**<br>本分支不存放任何业务源码，专职管理 GitHub Actions 联合总装流水线（`.github/workflows/package-*.yml`）。 | 自动拉取上述两分支源码，联合打包并发布 GitHub Releases |

---

## 二、 代码提交与双轨修补规范（核心铁律）

为了使新用户（全量刷机）和老用户（增量热更新）都能无缝获得更新，**代码修改与提交流程必须严格遵循以下规范**：

### 1. 通用增量文件维护（面向 `rootfs-overlay/`）
* **规则**：任何需要在容器 Linux 系统（`/data/adb/dsha/rootfs/`）内新增或修改的文件，**一律放在 `rootfs-overlay/` 对应路径下**。
  - 例如修改当前移动端样式：修改 `rootfs-overlay/root/dsh-mobile-lite/lib/client.js`；
  - 例如新增局域网代理实体：放入 `rootfs-overlay/root/.dsh/dsha-lan-proxy.js`；
  - 例如修改系统解析或 hosts：放入 `rootfs-overlay/etc/resolv.conf`。
* **通用复用机制**：
  - **Full 完整包**：打包引擎（`tools/dynamic-rootfs-merge.sh`）会自动将 `rootfs-overlay/` 动态镜像熔铸入 `rootfs.tar.gz` 底包中；
  - **Lite 包**：Full 包已合并当前提交；Lite 仍作为更新器保留安装器、基础控制脚本和 `rootfs-overlay/`，只移除已合并、不再需要重复分发的 `patches/`。
  - **红线约束**：**严禁在安装脚本中针对具体业务文件名进行硬编码！** Lite 通过 `rootfs-overlay/` 通用镜像通道应用容器文件更新；已合并到 Full 的现场补丁不再打入 Lite。

### 2. 基础控制脚本维护（面向 `scripts/` 与 `magisk-module/scripts/`）
* **范围**：`start.sh`、`stop.sh`、`status.sh`、`term.sh`、`lan-proxy.sh`、`idle-freezer.sh`、`block-guard.sh`。
* **规则**：
  - 这些脚本由宿主机 Magisk/KernelSU 调度，负责运行时控制；
  - 严禁在此目录混入任何现场增量补丁；Full 包与 Lite 包均会打包此目录；
  - 刷入 Lite 更新器时，安装器通过物理音量键确认是否覆盖基础控制脚本。

### 3. 现场执行增量补丁维护（物理隔离：面向 `patches/` 与 `magisk-module/patches/`）
* **定位**：`patches/` 仅用于需要一次性现场迁移时的短期补丁，不作为 Lite 的常驻内容。
* **当前状态**：当前补丁已合并进 Full 底包与 overlay，Lite 不再携带 `patches/*.sh`。
* **维护规则**：若未来确实需要不可由 overlay 表达的一次性现场动作，再单独评估是否临时加入补丁；不得默认将历史补丁重新打入 Lite。

---

## 三、 GitHub Actions 工作流文件规范（`.yml`）

流水线集中在 `dsha-for-root.x` 分支的 `.github/workflows/` 目录下，严格区分**全量发版**与**轻量发版**：

### 1. 全量发版流水线：`.github/workflows/package-all.yml`
* **定位**：对外交付的**全家桶正式大版本**。
* **交付产物（三大件齐全）**：
  1. `DSHA-FR <版本>.apk`（Android 前端安装包）
  2. `dsha_ksu_native_full.zip`（全内置完整刷机模块，含底包，约 200MB）
  3. `dsha_ksu_native_lite.zip`（极速热更新补丁模块，约 2MB）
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
  2. `dsha_ksu_native_lite.zip`（极速热更新补丁模块，约 2MB）
  3. 对应的 SHA-256 校验和文件。
* **触发标签（Tags）规则**：
  ```yaml
  tags:
    - "*lite*"
    - "*Lite*"
  ```
* **核心红线**：
  - **轻量打包严禁编译 Full 完整包，严禁下载 200MB 底包！**
  - 构建产物只保留 APK + Lite，实现秒级编译与极速交付。

---

## 四、Lite 更新器行为

Lite 保留模块安装器、模块生命周期文件、`scripts/` 基础控制脚本和 `rootfs-overlay/` 容器更新层。刷入时用户分别确认是否应用 overlay、是否覆盖基础控制脚本。当前已合并进 Full 的现场补丁不再放入 Lite。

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
* **公开精简版必须另行验收**：`--clean` 是脱敏导出，不会自动裁掉本机后装的 FFmpeg、Tesseract OCR、aapt 及专用依赖。按 [导出指南的精简规则与步骤](docs/HOW_TO_UPDATE_ROOTFS.md#四公开精简版的固定规则与步骤) 完成离线裁剪、包登记同步、依赖检查和运行验证后，才可交付或作为 Full 输入；不要用 `--full` 跳过这一过程。当前方案保留 Node 开发头文件及 smooth-stream。Full 打包默认获取 `0.3.0-alpha.1-rootfs`，并在 overlay 合成前强制校验 SHA-256；自定义 tag 必须同时设置其校验值。

在 `dsh-magisk` 分支根目录下，执行 `scripts/build-module.sh`：

### 1. 单独打包 Lite 更新器
```bash
bash scripts/build-module.sh --lite
```
* 产物：`dist/dsha_ksu_native_lite.zip`；
* 特性：包含 `scripts/` 基础控制脚本和 `rootfs-overlay/` 容器更新资产，不包含已合并到 Full 的 `patches/*.sh` 现场补丁。

### 2. 打包全内置完整包 (Full)
```bash
bash scripts/build-module.sh full
```
* 产物：`dist/dsha_ksu_native_full.zip`；
* 特性：自动检测本地 `rootfs.tar.gz`（若无则自动拉取基准底包），调用 `dynamic-rootfs-merge.sh` 将 `rootfs-overlay/` 深度熔铸入底包。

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
   git tag 0.1.5rc.2-u3
   git push origin 0.1.5rc.2-u3
   ```
   👉 触发 `package-all.yml`，自动构建三大交付物并同步发布至 Release。

2. **发布轻量补丁版本（产出 APK + Lite 两件套）**：
   ```bash
   git tag 0.1.5rc.2-u3.1-lite
   git push origin 0.1.5rc.2-u3.1-lite
   ```
   👉 触发 `package-lite.yml`，仅构建 APK + Lite 模块，绝不编译 Full 包。
