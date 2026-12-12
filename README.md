# DSHA for Root CI 持续交付与打包总装分支 (`dsha-for-root.x`)

> **架构定位与职责契约**：  
> 本分支为 **统一 CI 自动化流水线调度与交付发布分支**，**本分支不存放任何业务源码**。  
> 专职调度、总装并对齐以下两个业务源分支：
> 1. **前端客户端源码分支**：`magisk-apk`（Android Java 17，纯 64 位原生 WebView 容器与硬件桥）
> 2. **核心底座与模块分支**：`dsh-magisk`（KernelSU / Magisk 原生 Linux chroot uid=0 运行时底座）

---

## 一、 核心交付物矩阵

根据不同发布场景，流水线产出严格标准化的交付物清单：

| 交付物名称 | 产物类型 | 源码源头 | 包含流水线 | 作用与适用场景 |
| :--- | :---: | :---: | :---: | :--- |
| **`DSHA-FR 0.3.0-alpha.1-u1.apk`** | Android 前端应用 | `magisk-apk` | **全量 & 轻量** | 原生 Android Root 客户端。实际文件名从源码 `app/build.gradle` 的 `versionName` 读取，两条流水线使用相同版本。 |
| **`dsha_ksu_native_lite.zip`** | 模块热更新外壳 | `dsh-magisk` | **全量 & 轻量** | 模块版本 `0.3.0-alpha.1`。本轮仅保留安装器、模块元数据与生命周期入口，无基础控制脚本、容器增量资产或现场补丁。 |
| **`dsha_ksu_native_full.zip`** | 模块全内置完整包 | `dsh-magisk` | **仅全量** | 模块版本 `0.3.0-alpha.1`。包含 `0.3.0-alpha.1-rootfs` 底包与 Full 层叠资产，供完整环境安装使用。 |

---

## 二、 核心发版流水线规范 (`.github/workflows/`)

为了彻底杜绝轻量发布误编译全量底包、以及全量发布遗漏轻量补丁的痛点，工程建立了**两套严格互斥、各司其职的 GitHub Actions 流水线**：

```text
.github/workflows/
├── package-all.yml   # 【全量发版流水线】必须构建三大件：APK + Full 完整包 + Lite 补丁包
└── package-lite.yml  # 【轻量发版流水线】专职极速热修：仅构建两件套 (APK + Lite)，严禁编译 Full 包
```

### 1. 全量发版流水线：`package-all.yml`
* **定位**：对外交付的**全家桶正式大版本**。
* **交付物（三大件齐全）**：
  1. `DSHA-FR 0.3.0-alpha.1-u1.apk`
  2. `dsha_ksu_native_full.zip`（含全量底包）
  3. `dsha_ksu_native_lite.zip`（本轮为空壳，无内置更新载荷）
  4. 对应 SHA-256 校验和清单。
* **触发标签（Git Tag）规则**：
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
  - **全量打包必须同时生成 Lite 增量包**（方便大版本同步提供快速补丁更新）；
  - **凡是标签包含 `lite` 或 `Lite`，本工作流必须绝对避让并禁止运行！**

### 2. 轻量发版流水线：`package-lite.yml`
* **定位**：快速迭代修复、控制脚本升级或插件补丁的**极速发布通道**。
* **交付物（纯两件套）**：
  1. `DSHA-FR 0.3.0-alpha.1-u1.apk`
  2. `dsha_ksu_native_lite.zip`
  3. 对应 SHA-256 校验和清单。
* **触发标签（Git Tag）规则**：
  ```yaml
  tags:
    - "*lite*"
    - "*Lite*"
  ```
* **核心红线**：
  - **轻量打包严禁编译 Full 完整包，绝对严禁去下载 200MB 底包！** 真正实现秒级流水线编译与低带宽快速交付。

---

## 三、 Full 资产与 Lite 更新载荷隔离

已纳入 `0.3.0-alpha.1-rootfs` 的历史补丁不再随 Lite 重复下发。本轮 Lite 是热更新空壳，不会把旧容器升级为新底包；需要完整环境时使用 Full 模块。

* **Full 资产**：`scripts/` 提供宿主基础控制脚本，`rootfs-overlay/` 由 `dynamic-rootfs-merge.sh` 熔铸入完整底包。
* **Lite 显式载荷**：仅从独立 `lite-update/scripts/` 与 `lite-update/rootfs-overlay/` 读取后续选定的更新文件，不自动复用 Full 的共享脚本、overlay 或历史 `patches/`。
* **本轮空壳**：上述 Lite 目录当前只有占位文件；外壳包含安装器、`module.prop`、`service/action/uninstall` 入口与 `META-INF`，保留后续受控更新能力，无载荷时不应用容器更新或覆盖宿主控制脚本。

---

## 四、 本地总装与测试命令

若需要在本地模拟 GitHub Actions 流水线总装，可在本分支根目录下直接运行：

```bash
# 给予脚本执行权限
chmod +x scripts/*.sh

# 本地一键总装测试（拉取 magisk-apk 与 dsh-magisk 并生成三大件与校验和）
bash scripts/package-all.sh
```

全量总装默认使用 [`0.3.0-alpha.1-rootfs`](https://github.com/2108282/DSHA-FR/releases/tag/0.3.0-alpha.1-rootfs) 底包（`721001235` 字节），SHA256 为 `7be285d07c66db9559d31521ecd846830cd2acfb952f84a5b5dcab34c998dc28`。CI 在下载后立即核验，模块构建脚本也会校验底包。

总装 Release 默认版本为 `0.3.0-alpha.1`，Lite 分流默认 Tag 为 `0.3.0-alpha.1-lite`。APK 实际版本独立读取源码 `versionName`，本轮始终命名为 `DSHA-FR 0.3.0-alpha.1-u1.apk`（含对应 `.apk.sha256`），不附加 `-lite`。

自定义底包仍可通过 `ROOTFS_TAG` 指定，但必须同时提供对应的 `ROOTFS_SHA256`：

```bash
ROOTFS_TAG="<底包 Release Tag>" ROOTFS_SHA256="<对应的 64 位 SHA256>" bash scripts/package-all.sh
```

GitHub Actions 手动触发时使用 `rootfs_tag` / `rootfs_sha256` 输入；默认 tag 的 SHA256 可留空，其他 tag 必须填写对应校验值。

---

## 五、 发版操作速查指引

1. **发布常规正式大版本（产出三大件：APK + Full + Lite）**：
   ```bash
   git tag 0.3.0-alpha.1
   git push origin 0.3.0-alpha.1
   ```
   👉 触发 `package-all.yml`，生成完整三大资产。

2. **发布极速补丁版本（产出两件套：APK + Lite 补丁）**：
   ```bash
   git tag 0.3.0-alpha.1-lite
   git push origin 0.3.0-alpha.1-lite
   ```
   👉 触发 `package-lite.yml`，秒级产出轻量交付物，不编译 Full 包。
