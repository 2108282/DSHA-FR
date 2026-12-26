# 0.12.5（本地候选）

兼容 DSH `0.4.0-alpha.2` 的聊天行标记，同时保留 `0.2.3-alpha.3` 的气泡结构。上一版 [v0.12.4](https://github.com/2108282/dsh-smooth-stream/releases/tag/v0.12.4) 已独立发布；本候选未发布、未安装到当前 profile。

## 布局与监听

- 追加消息先识别行上的 `data-chat-steering-batch`，再兼容旧版节点槽的直接子气泡。保留空回复时，后续批次首条仍按宿主的字号和间距显示，不被当成普通相邻行。
- 宿主标记 `data-chat-empty` 的行不参与间距。标记消失时重新检查当前槽，包括等待期间到达的内容。没有槽的空行、空槽和保留的空外壳均不额外占用间距；可见回复和命令卡仍使用原生间距。
- 每个 Flow 共用一个观察器处理结构以及 `data-slot`、`data-chat-empty`、`data-chat-steering-batch` 三种属性。只为有需要的浅层 class 和直接文本保留局部观察，不写入宿主标记，不对历史行做逐帧扫描。
- 未修改工具执行、逐字播放队列、三帧优化、弹簧滚动、原生折叠或设置。已移除 `engines.dsh` 并放宽 `@deepseek-ai/dsh-client-ui-chat`、`@deepseek-ai/dsh-client-ui-renderer` peer 声明为 `*`，不再限制 DSH 版本号。

## 回归验证

- 类型检查、25 个测试文件共 662 项测试、构建及产物检查通过。覆盖 1,000 条原生空行共享一次观察注册、尾行多标记合并更新、深层同名属性隔离及卸载清理。
- 在 80 轮历史后连续加入 3 张工具卡，后两张先返回，首张摘要晚到。断言可见顺序、历史节点复用及用户上滚后不被拉到底部。另验证原生过程组折叠释放等待、重开时保留晚到摘要且不重建已显示的回复。
- 离线 Chromium 158 加载构建后的客户端、官方 `ChatNodeSeat` 和聊天及分组样式。`0.4.0-alpha.2`、`0.2.3-alpha.3` 各测 375 与 1024 CSS 像素宽度，四种组合通过。服务、行内容和保留的空回复外壳使用测试夹具，不是完整 DSH 页面或 Android WebView 实测，不推断帧率收益。

| 默认字号下的场景 | 0.12.4 对照（alpha.2，375px） | 0.12.5（四种组合） |
|---|---:|---:|
| 保留空回复之后的追加批次首条 | 4px | 44px |
| 空回复槽之后的普通行 | 12px | 4px |
| 无槽空行的上边距 | 4px | 0px |
| 可见回复之后的普通行 | 12px | 12px |
| 分组内两条可见工具之间夹 50 个空槽 | 4px | 4px |

字号增量为 3px 时，追加批次首条间距为 47px；加载更早历史的控件出现后，首行间距由 0px 变为 4px。命令、上下文和重试卡片由空变为可见时，后续用户行间距由 4px 变为 12px。

## 从源码复测

在已按锁文件安装开发依赖的源码目录运行。将 `DSH_INSTALL_DIR` 指向提供目标 Chat 源码及样式的 DSH CLI 包目录，`CHROMIUM_PATH` 指向可用的 Chromium 可执行文件。

```sh
pnpm typecheck
pnpm test --silent --reporter=dot --maxWorkers=2 --testTimeout=30000 --no-color
pnpm build
node scripts/check-lib-fresh.mjs
node --check lib/client.js && node --check lib/index.js
pnpm test:layout
```

布局脚本先检查目标宿主，再检查锁文件对应的 Chat；解析到同一包时只跑一次。可设置 `SMOOTH_CLIENT` 指向原版构建的 `lib/client.js` 进行负对照；旧版不满足新断言时脚本以非零状态退出。脚本不访问用户会话，也不要求安装插件。
