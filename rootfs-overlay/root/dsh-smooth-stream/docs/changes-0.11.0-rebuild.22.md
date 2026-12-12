# 0.11.0-rebuild.22

修复实时 Assistant 队列的空 Markdown wrapper 仍参与宿主 flex 布局、提前贡献块间距的问题。

## 实测依据与处理

- rebuild.21-probe 的 step 6、7、9 中，三个文本投影均为空时，所在行已有 32px 高度；上下 margin 均为 0，随后 scrollTop 同样前进 32px。
- 宿主 AssistantMarkdown 对每个文本块保留 Markdown div，块列采用 16px gap。三个零高度子项之间仍有两段 gap。
- 在既有播放 template anchor 上启用局部 CSS，仅使官方块列中真正 `:empty` 的直接 div 退出布局。文本产生 DOM 子内容时自动恢复，不需要额外观察器或扫描。
- 原始块内容、数组索引、React key、组件实例及队列逻辑保持不变；正常段落、代码、图片和 reasoning 内容不匹配这条空项规则。
- 只对曾参与本轮实时投影的 Assistant owner 生效。播放结束后保留该 owner 的空项处理，关闭平滑功能时恢复宿主布局；静态历史不启用此规则。

## 回归与验收边界

回归使用依赖中实际的 AssistantMarkdown / MarkdownText，输入空格、换行和可见单字符，检查空项 display、可见内容恢复、原始字符与块顺序、DOM 实例保持以及开关恢复。原有回归继续覆盖图片/未知块准入、reasoning 折叠、后台与 Suspense 恢复。

jsdom 的 CSS/DOM 断言不替代真实浏览器的 flex 像素测量。此修订针对已定位的 32px 内部空块间距；未重写宿主外层行 margin，也不据此宣称所有视觉空白均已消除。

保留 rebuild.21-probe 的诊断字段。本包由用户自行安装；不更改运行 profile，不发布 npm，不重启 DSH。
