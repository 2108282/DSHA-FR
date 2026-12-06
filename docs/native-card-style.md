# 原生页面卡片样式入口

适用于 APK 普通页面中由 `ModernCardView` 绘制的分组大卡片，例如设置、启动、插件、配置、主题通知、数据与备份、外部连接、手机操控和凭据页面。弹窗保持原有样式。

## 页面填充与描边

- **页面统一填充：`R.color.page_card_glass`**。浅色模式在 `app/src/main/res/values/colors.xml` 定义为 `#1AFFFFFF`；深色模式在 `values-night/colors.xml` 定义为 `#1A161B24`。8 位 Alpha `0x1A` 对应约 10.2% 不透明度，是 10% 的近似值。
- **页面统一描边：`R.color.page_card_outline`**。浅色为 `#CCE5E7EB`，深色为 `#CC2A3344`；RGB 与 `line_soft` 完全相同，仅将不透明度从约 55% 提高到约 80%，仅用于页面卡片。
- **自绘组件：`ModernCardView`** 默认读取页面填充和描边。两者分别绘制；描边宽度保持 1dp，阴影、文字、图标和点击效果保持原样。
- 新增同类页面大卡片应复用 `ModernCardView`。不要通过整个 View 的 `alpha` 调整填充，否则文字、图标和描边会一起变淡。

## 保持原样的范围

- **弹窗入口：`ModernCardView.applyDialogPalette`** 继续使用原有 `card_glass`、`line_soft` 及莫奈混色规则。`DshaDialogBuilder` 在显示时统一应用弹窗配色，`CardSheet` 也通过此入口应用弹窗样式。
- `card_glass` 保留原来的浅色约 70%、深色约 88% 不透明度，供弹窗、底部导航及现有 XML 背景使用。
- `bg_card`、`bg_card_clickable`、`bg_card_pill`、`m3_card_expressive` 及其列表条目、模型发现选项和弹窗预览均保持原样。
- 输入槽、菜单、按钮、图标底座、终端内容区、关于页 Logo、手机悬浮控制层和 Web 聊天页面保持原样。
- 快捷对话抽屉继续使用自己的日夜透明度设置与配色。

这是 App 内部背景合成，不会单独使 Activity 透出手机桌面。边框可见程度取决于其颜色与底层背景的对比度。
