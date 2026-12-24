import type { ClientContext } from '@deepseek-ai/dsh-client-runtime/client'
import { getFrame } from '../core/frame.ts'

/**
 * 带有平滑退出动画关闭左侧抽屉
 */
export function closeLeftDrawerAnimated(ctx?: ClientContext): void {
  const frame = getFrame()
  const drawer = frame?.querySelector<HTMLElement>(':scope > [class*="sidebarCol"], [class*="sidebarCol"]')
  const mask = frame?.querySelector<HTMLElement>('[class*="drawerMask"], [data-sidebar-mask]')

  if (!drawer) {
    if (ctx) ctx.layout.toggleSidebar()
    return
  }

  // 1. 抽屉平滑滑出屏幕外
  drawer.style.transition = 'transform 0.28s var(--ds-ease-in-out, ease-in-out)'
  drawer.style.transform = 'translateX(-110%)'

  if (mask) {
    mask.style.transition = 'opacity 0.28s var(--ds-ease-in-out, ease-in-out)'
    mask.style.opacity = '0'
  }

  // 2. 动画结束（280ms）后正式提交宿主折叠状态
  setTimeout(() => {
    drawer.style.transition = ''
    drawer.style.transform = ''
    if (mask) {
      mask.style.transition = ''
      mask.style.opacity = ''
    }
    if (frame && !frame.hasAttribute('data-sidebar-collapsed')) {
      if (ctx) {
        ctx.layout.toggleSidebar()
      } else {
        const toggleBtn = document.querySelector<HTMLElement>('[data-mobile-nav="toggle"], [data-sidebar-toggle]')
        toggleBtn?.click()
      }
    }
  }, 280)
}

/**
 * 关闭右侧 Files 面板：直接触发官方原生平滑收起过渡，杜绝多重平移与闪烁
 */
export function closeRightSidebarAnimated(): void {
  const panel = document.querySelector<HTMLElement>(
    '[data-sidebar-right-panel][data-sidebar-right-open], [data-sidebar-right-open]'
  )
  const closer = panel?.querySelector<HTMLElement>('[data-sidebar-right-toggle]') ||
                 document.querySelector<HTMLElement>(
                   '[data-sidebar-right-toggle], button[aria-label*="收起右侧边栏"], button[aria-label*="Collapse right sidebar"]'
                 )

  if (typeof closer?.click === 'function') {
    closer.click()
  } else {
    dispatchEscape()
  }
}

/**
 * 安全派发 Escape 键盘事件
 */
function dispatchEscape(): void {
  if (typeof document === 'undefined') return
  const event = typeof KeyboardEvent !== 'undefined'
    ? new KeyboardEvent('keydown', {
        key: 'Escape',
        code: 'Escape',
        keyCode: 27,
        which: 27,
        bubbles: true,
        cancelable: true,
      })
    : { key: 'Escape', bubbles: true }
  document.dispatchEvent(event as any)
}

/**
 * 关闭设置模态弹窗
 */
function closeSettingsModal(): void {
  dispatchEscape()
  const closeBtn = document.querySelector<HTMLElement>(
    '[data-shortcut-modal="settings"] button:has(svg), [role="dialog"][data-shortcut-modal="settings"] button:has(svg)'
  )
  closeBtn?.click()
}

/**
 * 判定元素是否真实可见：排除自身或祖先被 hidden / inert / display:none 隐藏的节点
 */
function isElementVisible(el: HTMLElement | null): el is HTMLElement {
  if (!el) return false
  if (typeof el.closest === 'function' && el.closest('[hidden], [inert]')) return false
  const cs = getComputedStyle(el)
  if (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse') return false
  if (typeof el.getClientRects === 'function' && el.getClientRects().length === 0) return false
  return true
}

/**
 * 按选择器优先级顺序查找第一个真实可见元素（避免单条 querySelector 受 DOM 顺序影响）
 */
function findFirstVisible(selectors: readonly string[], root: ParentNode = document): HTMLElement | null {
  for (const selector of selectors) {
    const nodes = root.querySelectorAll<HTMLElement>(selector)
    for (const node of nodes) {
      if (isElementVisible(node)) return node
    }
  }
  return null
}

/**
 * 全面屏手势响应核心：根据当前顶层页面自动触发对应退出动作
 *
 * @param ctx 插件上下文（可选）
 * @returns 
 *  - true: 消费了返回手势（关闭了设置/抽屉/文件栏/插件页/自动化任务等）
 *  - 'none': 处于底层的【普通对话页】，不工作
 */
export function triggerMobileBack(ctx?: ClientContext): true | 'none' {
  // =========================================================================
  // 1. 检测【设置页 / 模态框】是否处于最上层
  // =========================================================================
  const settingsModal = document.querySelector<HTMLElement>(
    '[data-shortcut-modal="settings"], [role="dialog"][data-shortcut-modal="settings"], [data-shortcut-modal="shortcuts"]'
  )
  if (settingsModal && getComputedStyle(settingsModal).display !== 'none') {
    // 优先检测设置弹窗内部是否处于二级子页面（如具体插件的配置表单、面包屑返回）
    const settingsSubBack = findFirstVisible([
      'button[class*="crumb"]',
      'button[class*="back"]',
      'button[aria-label*="返回"]',
      'button[aria-label*="Back"]',
      '[class*="detailTop"] > button',
    ], settingsModal)
    if (settingsSubBack) {
      settingsSubBack.click()
      return true
    }

    closeSettingsModal()
    return true
  }

  const genericModal = document.querySelector<HTMLElement>('[role="dialog"][aria-modal="true"]')
  if (genericModal && getComputedStyle(genericModal).display !== 'none' && !genericModal.querySelector('[data-dsh-market-root]')) {
    dispatchEscape()
    return true
  }

  // =========================================================================
  // 2. 检测【左侧会话抽屉】是否处于最上层
  // （同时兼顾 frame 属性与原生 sidebarCol 可见性）
  // =========================================================================
  const frame = getFrame()
  const hasCollapsedAttr = frame ? frame.hasAttribute('data-sidebar-collapsed') : true
  const drawerEl = document.querySelector<HTMLElement>('[class*="sidebarCol"]')
  let drawerVisible = false
  if (drawerEl) {
    const cs = getComputedStyle(drawerEl)
    drawerVisible = cs.display !== 'none' && cs.visibility !== 'hidden' && cs.transform === 'none'
  }

  if ((frame && !hasCollapsedAttr) || drawerVisible) {
    closeLeftDrawerAnimated(ctx)
    return true
  }

  // =========================================================================
  // 3. 检测【右侧文件栏 / 侧边栏】是否处于最上层
  // =========================================================================
  const openRightPanel = document.querySelector<HTMLElement>(
    '[data-sidebar-right-panel][data-sidebar-right-open], [data-sidebar-right-open]'
  )
  if (openRightPanel) {
    const cs = getComputedStyle(openRightPanel)
    const rect = openRightPanel.getBoundingClientRect()
    const inViewport = (rect.width > 0 && rect.right > 0 && rect.left < window.innerWidth) ||
                       openRightPanel.offsetWidth > 0
    const isVisible = cs.display !== 'none' && cs.visibility !== 'hidden'
    if (isVisible && inViewport) {
      closeRightSidebarAnimated()
      return true
    }
  }
  if (frame?.hasAttribute('data-aionui-explorer-open')) {
    frame.removeAttribute('data-aionui-explorer-open')
    return true
  }

  // =========================================================================
  // 4. 检测【插件市场 / 插件管理 / 全局主面板】是否处于最上层
  // =========================================================================
  
  // 4.1 独立弹层型插件市场 (dsh-market)
  const marketRoot = document.querySelector<HTMLElement>('[data-dsh-market-root]')
  if (marketRoot && getComputedStyle(marketRoot).display !== 'none') {
    // 检查市场内部是否有打开的模态子弹层 (如评论、更新日志、确认弹窗)
    const marketModal = document.querySelector<HTMLElement>(
      '[data-dsh-market-portal] [role="dialog"], [data-dsh-market-root] [role="dialog"], [class*="confirmModal"], [class*="notesModal"], [role="dialog"]:has([class*="groupAddModal"])'
    )
    if (marketModal && getComputedStyle(marketModal).display !== 'none') {
      const modalClose = marketModal.querySelector<HTMLElement>(
        'button[aria-label*="关闭"], button[aria-label*="Close"], button[class*="close"], button:has(svg)'
      )
      if (modalClose) {
        modalClose.click()
      } else {
        dispatchEscape()
      }
      return true
    }

    // 检查市场内部是否有二级返回按钮
    const detailBackBtn = marketRoot.querySelector<HTMLElement>(
      'button[class*="back"], button[aria-label*="返回"], button[title*="返回"], [class*="detail"] button:has(svg)'
    )
    if (detailBackBtn && getComputedStyle(detailBackBtn).display !== 'none') {
      detailBackBtn.click()
      return true
    }

    const marketCloseBtn = marketRoot.querySelector<HTMLElement>('button:has(svg)')
    if (marketCloseBtn) {
      marketCloseBtn.click()
    } else {
      dispatchEscape()
    }
    return true
  }

  // 4.2 插件管理器面板（包含官方 [data-plugin-panel] 及侧边栏激活的全局面板）
  const pluginPanel = findFirstVisible(['section[data-plugin-panel]', '[data-plugin-panel]'])
  const hasGlobalPanel = findFirstVisible([
    '[class*="panelRow"][aria-current="page"]',
    '[data-global-panel]',
  ]) !== null

  if (pluginPanel || hasGlobalPanel) {
    // 按层级优先级顺序查找真实可见的返回按钮，避免：
    // 1) DSH 0.4.0 窄屏隐藏的 detailPane[hidden] 中残留按钮被误点导致列表页无法退出；
    // 2) 单条 querySelector 按 DOM 顺序先命中 mobileBar，跳过 RowDetail / returnCrumb 等更深子页。
    const subpageBackBtn = findFirstVisible([
      // 1. 最深层子页 / 详情内面包屑（RowDetail、跨 Tab 来源返回、发现页详情、tabPage 等）
      '[data-plugin-row-detail] button[class*="crumb"]',
      '[data-plugin-row-detail] [class*="detailTop"] > button',
      '[data-plugin-detail] [class*="detailBackBar"] button',
      '[data-plugin-detail] button[class*="crumb"]',
      '[data-plugin-item-detail] button[class*="crumb"]',
      '[data-market-detail] button[class*="crumb"]',
      '[data-plugin-panel] [class*="detailTop"] > button',
      '[data-plugin-panel] button[class*="crumb"]',
      // 旧版（<= 0.3.x）更多实验性插件列表顶部的返回按钮
      '[data-plugin-panel] button[class*="moreBack"]',
      'header[class*="moreHead"] button',
      // Git 等第三方面板子级关闭/返回
      '[class*="dsgDetailMask"] [class*="dsgDetailClose"]',
      '[class*="dsgDetailClose"]',

      // 2. DSH 0.4.0 窄屏双栏 Workspace：详情页退回插件列表
      '[data-plugin-panel] [data-compact] [class*="mobileBar"] button[class*="back"]',
      '[data-plugin-panel] [data-compact] [class*="mobileBar"] button',

      // 3. 通用无障碍/语义返回兜底（兼容旧版及未知第三方面板）
      '[data-plugin-panel] button[aria-label*="返回"]',
      '[data-plugin-panel] button[aria-label*="Back"]',
      '[data-plugin-panel] button[title*="返回"]',
      '[data-global-panel] [class*="crumb"]',
      '[data-global-panel] button[class*="back"]',
      '[data-global-panel] button[aria-label*="返回"]',
      '[data-global-panel] button[aria-label*="Back"]',
    ])

    if (subpageBackBtn) {
      subpageBackBtn.click()
      return true
    }

    // 只有在确认没有二级返回按钮（确实处于插件列表主页）时，才退出整个插件面板返回会话
    if (ctx && typeof (ctx.layout as any)?.selectPanel === 'function') {
      ;(ctx.layout as any).selectPanel(null)
    } else {
      const activePanelRow = document.querySelector<HTMLElement>('[class*="panelRow"][aria-current="page"]')
      activePanelRow?.click()
    }
    return true
  }

  // =========================================================================
  // 5. 检测【自动化任务页 / Taskboard】是否处于最上层
  // =========================================================================
  const isTaskboardActive = document.documentElement.hasAttribute('data-dsh-taskboard-active')
    || document.querySelector('[data-dsh-taskboard-board]') !== null

  if (isTaskboardActive) {
    const taskboardExitBtn = document.querySelector<HTMLElement>(
      '[data-dsh-taskboard-board] button[class*="close"], [data-dsh-taskboard-board] button[class*="exit"], [data-mobile-nav="fab"]'
    )
    if (taskboardExitBtn) {
      taskboardExitBtn.click()
    } else {
      window.history.back()
    }
    return true
  }

  // =========================================================================
  // 6. 处于底层的【普通对话页】
  // =========================================================================
  return 'none'
}

/**
 * 安装全面屏手势分发器
 * 注意：必须无条件直绑 window，严禁套在 MOBILE_QUERY 媒体查询门控中！
 */
export function installMobileBackDispatcher(ctx: ClientContext): void {
  const boundTrigger = (): true | 'none' => triggerMobileBack(ctx)

  // 1. 无条件立即挂载在 window 上，保证 WebView 随时可调
  if (typeof window !== 'undefined') {
    ;(window as any).triggerMobileBack = boundTrigger
    ;(window as any).__dshTriggerMobileBack = boundTrigger
  }

  // 2. 挂载到 ctx.effect 生命周期中进行卸载管理
  ctx.effect(() => {
    return () => {
      if (typeof window !== 'undefined') {
        if ((window as any).triggerMobileBack === boundTrigger) {
          delete (window as any).triggerMobileBack
        }
        if ((window as any).__dshTriggerMobileBack === boundTrigger) {
          delete (window as any).__dshTriggerMobileBack
        }
      }
    }
  }, 'dsh-quickchat-gesture: mobile back dispatcher')
}
