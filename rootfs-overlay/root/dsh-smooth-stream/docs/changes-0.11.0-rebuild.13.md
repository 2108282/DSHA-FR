# 0.11.0-rebuild.13：卡片内部追加与纯净 QuickChat 生命周期修复

接续 rebuild.12。本版针对长历史会话仍可能出现的第二条确定性热点，以及 Pure QuickChat 前后台通知不一致做最小修复。没有改变吐字参数、滚动开关或协议顺序。

## 已确认的问题与修复

- 当正文文本容器后面还有固定按钮/页脚时，逐条追加的新叶虽然是容器尾部，却位于整张卡的既有尾节点之前。旧适配路径会对整张卡重新排序、重建 segment 索引并触发共享队列更新。现在对同一可见 target 的纯尾追加用二分定位卡内插入点，只插入新增区间，保留固定后继的顺序与来源身份；复杂编辑、移动、多个 target 交错追加和可见性变化继续走安全 fallback。
- 追加路径为新来源分配有限深度的整数 order tuple，避免按追加次数不断增长键深度；已有 footer/button 的 order 不变。来源订阅、交互按钮和播放前缀保持原语义。
- Pure QuickChat 原先只在自定义唤起脚本中伪造 `visibilitychange`、`focus` 和 `offline/online`，缺少 Activity 的 background 通知；初次启动和热唤起还可能重复触发。现在与经典模式一样由 `onResume`/`onPause`/`onStop` 驱动 `dsha:foreground`/`dsha:background`，移除伪网络事件和 dismiss 前的重复暂停。

## 可复现计数

用 1000 个历史来源、正文容器后固定 `Copy` 按钮，逐条追加 40/80/160 个正文叶：

| 追加叶数 | 修改前整卡排序重建 | 修改后整卡排序重建 | 修改后队列索引写入 |
| ---: | ---: | ---: | ---: |
| 40 | 40 | 0 | 80 |
| 80 | 80 | 0 | 160 |
| 160 | 160 | 0 | 320 |

这是操作计数，不是 Android WebView 毫秒或帧率。复杂编辑仍可能移动较长后缀，不能泛化为所有 DOM 变更均为常数复杂度。

## 验证

- 全量 Vitest：24 个测试文件、457 项通过。
- TypeScript 严格检查、构建和 `git diff --check` 通过。
- 新增固定 footer、嵌套容器、批量 Fragment、移动后继续追加、真实 remount 前缀保持回归；已有历史队列、Suspense、工具控制和生命周期相关回归继续通过。
- Android `:app:compileStandardDebugJavaWithJavac` 通过；尚未云端构建、签名或安装 APK。

## 边界

- 当前没有连接页面的 WebView 主线程/帧间隔采样，也没有实体设备后台恢复的性能时间线；因此不能声称后台卡顿已由单一原因完全解决。
- 插件包与 APK 源码的本地构建不等于设备已加载；安装状态分别以插件管理器 application 结果和 APK 安装回执为准。
