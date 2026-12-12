/**
 * 左侧栏抽屉遮罩：只去掉底色与背景模糊。
 * 保留遮罩的命中区域及官方点击收起逻辑。
 */
export const SIDEBAR_MASK_CSS = `
[data-sidebar-drawer] > [data-sidebar-mask] {
  background: transparent !important;
  backdrop-filter: none !important;
  -webkit-backdrop-filter: none !important;
}
`
