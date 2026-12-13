# DSHA 原生底包导出与迭代

本文说明如何从已准备好的原生 Ubuntu ARM64 环境导出底包，并生成 KernelSU / Magisk Full 模块。构建与补丁分工见 [BUILD](../BUILD.md)。本地仓库清理不需要升级或修改当前安装的 DSH 环境。

## 一、运行环境

- 根文件系统在 Android 宿主的 `/data/adb/dsha/rootfs/`。
- 容器内 Node.js、pnpm 和 DSH 命令位于 `/usr/local/bin/`。
- 官方 DSH 发布包位于 `/usr/local/lib/node_modules/@deepseek-ai/dsh/`；它是运行依赖，不是本仓库的编辑目标。
- 3095 设备桥凭据位于容器内 `/root/.dsh/.bridge_token`，不能进入公开产物。

若确需升级官方 DSH，先取得单独的维护授权并结束依赖该环境的任务，按官方发布渠道完成升级与验证。不要把全局安装目录当作 Git 工作树执行拉取或本地构建。

## 二、进入导出环境

在 Android 宿主终端进入原生容器：

```sh
su -mm -c "/data/adb/dsha/scripts/term.sh"
```

导出器依赖容器内的 Bash、DSH 与 Linux 文件系统路径，不在 Android 宿主直接运行。在容器内进入实际检出的 `dsh-magisk` 仓库根目录，确认环境与备份已就绪。

## 三、导出与打包

```sh
# 公开发布：排除个人数据和后装插件，并准备纯净 profile
bash tools/export-rootfs.sh

# 显式附加当前已安装的 smooth-stream 发行文件与默认配置
bash tools/export-rootfs.sh --include-smooth-stream

# 导出后联动生成 Full 模块（不执行下文的离线精简，不用于当前精简版交付）
bash tools/export-rootfs.sh --full

# 个人整机克隆：包含个人插件、配置与会话，不可公开分享
bash tools/export-rootfs.sh --clone
```

脚本只读检查已安装的 DSH，并将脱敏 profile、依赖链接和清单写入临时导出目录及归档。不修补官方包和依赖，不回写正在使用的插件或仓库 overlay；`--full` 只联动本地构建，不部署或重启设备服务。

公开模式在导出流中排除虚拟挂载、临时数据、会话与凭据，注入纯净 profile，并使用可用的 pigz 或 gzip 生成 `rootfs.tar.gz`。公开发布前仍须检查产物，确认没有个人记录、密钥或设备专属凭据。

- 公开模式不携带 classic-chat 的旧实体、安装立牌、普通插件源码及旧 profile 锁文件；Web profile 仅注册当前五个内置插件，避免残留第三方路径。
- `--include-smooth-stream` 从当前 Web profile 复制 smooth-stream 的发行清单文件到归档中的 `/root/dsh-smooth-stream`，注册为附加内置插件，并链接 DSH 自带的 schemastery；不携带其开发依赖、个人配置或插件归档缓存。当前运行 profile 不变。
- Git 登录凭据、远程访问 TLS 私钥/配对状态、侧栏线索数据、维护备份、私人技能副本、后装语音模型和临时 obscura 工具均不进入公开底包。公开导出自动排除下表中的 Node.js 开发工具。个人克隆不受此规则影响。
- 前代已含的 Java 21 运行时、JADX、REA、DSH 官方生产闭包及共享运行模块继续保留，不因目录大就裁剪。
- pigz 默认使用两个线程；可用 `PIGZ_THREADS=2 bash tools/export-rootfs.sh --output <新产物路径>` 显式控制并行度，降低手机负载。
- 导出前可运行 `python3 scripts/test-rootfs-export.py -v`，用隔离归档验证脱敏排除、内置清单及软链过滤。该测试不读取或修改真实系统文件。

- 默认底包输出：`/sdcard/Download/DSHA/rootfs.tar.gz`，可用 `--output` 指定。
- Full 模块输出：当前仓库的 `dist/dsha_ksu_native_full.zip`。
- Lite 模块不携带新底包，使用 `bash scripts/build-module.sh --lite` 单独构建。

## 四、公开精简版的固定规则与步骤

`--clean` 自动脱敏并排除指定的 Node.js 开发工具。后装系统包仍需按以下步骤离线裁剪和验收。禁止为了打包而卸载正在运行的系统软件。

### 内容边界

| 内容 | 当前精简版规则 |
|---|---|
| FFmpeg / ffprobe、Tesseract OCR、aapt | 从交付归档剔除工具、OCR 模型及仅供它们使用的依赖 |
| 工具带入的音视频、Mesa/LLVM、OCR 等库 | 按包归属与依赖检查裁剪；保留程序仍需使用的库必须留下，不能按库名通配删除 |
| DSH 官方生产闭包、Node / npm / pnpm、Python、curl | 保留。插件预览和打包需要 `npm view` 与 `npm pack`。保留包管理器内部依赖（包括私有 node-gyp），不要递归删除同名模块或所有类型声明 |
| 五个原有内置插件及 smooth-stream | 本次发布方案保留；smooth-stream 只带发行文件、依赖链接与默认配置，不带开发依赖或个人配置 |
| Java 21 运行时、JADX、REA、DSH 共享运行模块 | 继续保留 |
| Node.js 开发工具 | 禁止预装 Node SDK 头文件、GDB / LLDB 脚本、全局 TypeScript（tsc、tsserver）、esbuild、独立 node-gyp、n、Corepack 和下载缓存。同步排除全局命令、`.bin` 与 profile 中对应的软链接 |
| 会话、凭据、工作区、浏览器记录、维护备份、插件缓存 | 按上文纯净导出规则排除 |

### 执行顺序

1. 确认本次组件版本和保留范围，在独立工作目录记录原始包与最终包，禁止覆盖旧基准。先运行 `python3 scripts/test-rootfs-export.py -v`，再用 `bash tools/export-rootfs.sh --clean --include-smooth-stream --output <原始包路径>/rootfs.tar.gz` 导出。此时得到的是**待裁剪原始包**，不直接交付，也不使用 `--full` 提前总装。
2. 在离线归档或独立解包副本中读取 `var/lib/dpkg/status` 与 `var/lib/dpkg/info/*.list`，确定上述工具及专用依赖的文件归属。共享文件不能随单个被删包移除；检查保留包的 `Depends` / `Pre-Depends` 和保留 ELF 的动态库依赖，保留仍被依赖的库。若必须保留的组件依赖目标工具，先解决冲突，不交付断依赖归档。
3. 仅对离线产物移除确认过的工具载荷、专用依赖、OCR 模型及失效软链接；同步归档内 dpkg 的 `status` / `status-old`、被移除包的 info 登记、apt `extended_states` 和 dpkg triggers，处理对应 alternatives 与生成缓存；针对保留库重新生成离线 `ld.so.cache`。不能只删除可执行文件，也不能复制当前机器的旧库缓存充数。
4. 重打包到新的最终目录，完成下面的验收。将本次裁剪计划、验证结果、组件版本、大小与 SHA-256 一起留档。历史裁剪脚本若绑定本机路径、包版本或旧清单，必须先核对并调整，不能直接复用。
5. 将验收通过的最终包、SHA-256 和对比报告复制到独立共享目录，复算复制后的 SHA-256。需要 Full 模块时，明确使用这个最终包作为构建输入，再按 [BUILD](../BUILD.md) 总装；不能误用初始导出包。旧交付的撤下或删除按本次用户授权执行。

### 交付验收

- gzip 完整性与 SHA-256 通过；归档路径无绝对路径或 `..` 越界，硬链接目标有效，保留文件的内容、权限和所有者与裁剪计划一致。
- 归档内 `ffmpeg`、`ffprobe`、`tesseract`、`aapt` 不存在；包登记与载荷一致；保留包和 ELF 不因本次裁剪新增缺失依赖。
- 检查最终归档及 Full 合成结果。`/usr/local/include/node`、`/usr/include/node{,js}`、`/usr/local/share/doc/node` 以及上表中独立工具的全局包和命令链接均须缺席。检查 `/usr/local/bin`、全局 `.bin` 和 profile 软链接，避免残留断链。新增安装位置或由 dpkg 管理的开发包须核对归属并同步更新排除规则和包登记。用 `npm --version` 和离线 `npm pack --ignore-scripts` 验证插件打包能力。
- 在独立解包目录执行 chroot 检查：`node --version`、`dsh --version`、Python 导入 `ssl` / `ctypes` / `sqlite3`、`pnpm --version`、`curl --version`、smooth-stream Host 模块导入。检查插件实体、profile 注册及全局软链接。不得启动额外 DSH 服务或占用现有端口。
- 对比压缩后的精确字节数，报告解压后目录增量时注明统计口径；新 DSH 版本可能合理增大，不能用固定体积阈值代替内容验收。

### 已验证的参考版本

| 版本 | 精确字节数 | 压缩大小 |
|---|---:|---:|
| 2026-11-24 旧发布基准（DSH 0.2.3-alpha.2） | 650,296,574 | 620.17 MiB |
| 2026-12-12 精简交付（DSH 0.3.0-alpha.1、smooth-stream 0.12.2） | 721,001,235 | 687.60 MiB |
| 2026-12-13 精简交付（DSH 0.3.0-rc.1、smooth-stream 0.12.4，排除 Node.js 开发工具） | 705,753,800 | 673.06 MiB |

12 月 12 日版的 SHA-256 为 `7be285d07c66db9559d31521ecd846830cd2acfb952f84a5b5dcab34c998dc28`。12 月 13 日版的 SHA-256 为 `cda89e46ecb71212d74d25e595ca1015aaf97b0ddeee66e9685c0e95192a70c4`，九项 chroot 检查通过。两版均剔除 162 个系统包，保留 268 个。后续版本按实际依赖重新核算。曾生成的 861,987,733 字节（822.06 MiB）原始版本已作废，不作为后续发布基准。

## 五、交付

核对底包和模块校验值后，再按 [BUILD](../BUILD.md) 对应的发布流程交付。公开底包与个人克隆必须分开保管，不能将克隆模式产物用于公开发布。
