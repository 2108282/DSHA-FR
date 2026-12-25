window.__ModuleLoader__.load({ id: "dsh-quickchat-gesture", factory: (require) => {
var __modules = {};
__modules["core/frame.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.findFrame = findFrame;
exports.getFrame = getFrame;
/**
 * 获取 AppFrame 外壳根节点：
 * 依次尝试插件打标的选择器、shell.overlay 父节点、以及带有 sidebarCol 的类名匹配。
 */
function findFrame() {
    if (typeof document === 'undefined')
        return null;
    const overlay = document.querySelector('[data-shell-overlay]');
    if (overlay?.parentElement)
        return overlay.parentElement;
    return document.querySelector('[data-mobile-nav="frame"], [class*="pI_x6G_frame"], [class*="frame"]:has(> [class*="sidebarCol"])');
}
function getFrame() {
    if (typeof document === 'undefined')
        return null;
    return document.querySelector('[data-mobile-nav="frame"]') ?? findFrame();
}

};
__modules["effects/mobile-back-dispatcher.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.closeLeftDrawerAnimated = closeLeftDrawerAnimated;
exports.closeRightSidebarAnimated = closeRightSidebarAnimated;
exports.triggerMobileBack = triggerMobileBack;
exports.installMobileBackDispatcher = installMobileBackDispatcher;
const frame_ts_1 = require("./core/frame.js");
/**
 * 带有平滑退出动画关闭左侧抽屉
 */
function closeLeftDrawerAnimated(ctx) {
    const frame = (0, frame_ts_1.getFrame)();
    const drawer = frame?.querySelector(':scope > [class*="sidebarCol"], [class*="sidebarCol"]');
    const mask = frame?.querySelector('[class*="drawerMask"], [data-sidebar-mask]');
    if (!drawer) {
        if (ctx)
            ctx.layout.toggleSidebar();
        return;
    }
    // 1. 抽屉平滑滑出屏幕外
    drawer.style.transition = 'transform 0.28s var(--ds-ease-in-out, ease-in-out)';
    drawer.style.transform = 'translateX(-110%)';
    if (mask) {
        mask.style.transition = 'opacity 0.28s var(--ds-ease-in-out, ease-in-out)';
        mask.style.opacity = '0';
    }
    // 2. 动画结束（280ms）后正式提交宿主折叠状态
    setTimeout(() => {
        drawer.style.transition = '';
        drawer.style.transform = '';
        if (mask) {
            mask.style.transition = '';
            mask.style.opacity = '';
        }
        if (frame && !frame.hasAttribute('data-sidebar-collapsed')) {
            if (ctx) {
                ctx.layout.toggleSidebar();
            }
            else {
                const toggleBtn = document.querySelector('[data-mobile-nav="toggle"], [data-sidebar-toggle]');
                toggleBtn?.click();
            }
        }
    }, 280);
}
/**
 * 关闭右侧 Files 面板：直接触发官方原生平滑收起过渡，杜绝多重平移与闪烁
 */
function closeRightSidebarAnimated() {
    const panel = document.querySelector('[data-sidebar-right-panel][data-sidebar-right-open], [data-sidebar-right-open]');
    const closer = panel?.querySelector('[data-sidebar-right-toggle]') ||
        document.querySelector('[data-sidebar-right-toggle], button[aria-label*="收起右侧边栏"], button[aria-label*="Collapse right sidebar"]');
    if (typeof closer?.click === 'function') {
        closer.click();
    }
    else {
        dispatchEscape();
    }
}
/**
 * 安全派发 Escape 键盘事件
 */
function dispatchEscape() {
    if (typeof document === 'undefined')
        return;
    const event = typeof KeyboardEvent !== 'undefined'
        ? new KeyboardEvent('keydown', {
            key: 'Escape',
            code: 'Escape',
            keyCode: 27,
            which: 27,
            bubbles: true,
            cancelable: true,
        })
        : { key: 'Escape', bubbles: true };
    document.dispatchEvent(event);
}
/**
 * 关闭设置模态弹窗
 */
function closeSettingsModal() {
    dispatchEscape();
    const closeBtn = document.querySelector('[data-shortcut-modal="settings"] button:has(svg), [role="dialog"][data-shortcut-modal="settings"] button:has(svg)');
    closeBtn?.click();
}
/**
 * 判定元素是否真实可见：排除自身或祖先被 hidden / inert / display:none 隐藏的节点
 */
function isElementVisible(el) {
    if (!el)
        return false;
    if (typeof el.closest === 'function' && el.closest('[hidden], [inert]'))
        return false;
    const cs = getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse')
        return false;
    if (typeof el.getClientRects === 'function' && el.getClientRects().length === 0)
        return false;
    return true;
}
/**
 * 按选择器优先级顺序查找第一个真实可见元素（避免单条 querySelector 受 DOM 顺序影响）
 */
function findFirstVisible(selectors, root = document) {
    for (const selector of selectors) {
        const nodes = root.querySelectorAll(selector);
        for (const node of nodes) {
            if (isElementVisible(node))
                return node;
        }
    }
    return null;
}
/**
 * 排除非导航用途但容易被模糊选择器误命中的按钮
 * （如插件市场中的 Back to top / 回到顶部 / 返回我的备注 / backup 按钮）
 */
function isNonNavigationBackCandidate(el) {
    const cls = el.getAttribute('class') ?? '';
    const label = (el.getAttribute('aria-label') ?? el.getAttribute('title') ?? '').trim().toLowerCase();
    if (label === '回到顶部' || label === 'back to top' || label === '返回顶部' || label === '返回我的备注')
        return true;
    if (cls.includes('topBtn'))
        return true;
    if (cls.includes('backup') && !cls.includes('backBtn') && !cls.includes('_back'))
        return true;
    return false;
}
/**
 * 按选择器优先级顺序查找第一个真实可见的导航返回按钮
 */
function findFirstBackButton(selectors, root = document) {
    for (const selector of selectors) {
        const nodes = root.querySelectorAll(selector);
        for (const node of nodes) {
            if (isElementVisible(node) && !isNonNavigationBackCandidate(node))
                return node;
        }
    }
    return null;
}
/**
 * 退出当前激活的全局主面板（内置插件管理、侧边栏插件市场等）
 */
function exitGlobalPanel(ctx) {
    if (ctx && typeof ctx.layout?.selectPanel === 'function') {
        ;
        ctx.layout.selectPanel(null);
    }
    else {
        const activePanelRow = findFirstVisible(['[class*="panelRow"][aria-current="page"]']);
        activePanelRow?.click();
    }
}
/**
 * 关闭插件市场（dshmarket）内部打开的子层（模态弹窗、主题全屏预览）
 */
function closeMarketSublayer(marketRoot) {
    const marketModal = findFirstVisible([
        '[data-dsh-market-portal] [role="dialog"]',
        '[data-dsh-market-root] [role="dialog"]',
        '[class*="confirmModal"]',
        '[class*="notesModal"]',
    ]);
    if (marketModal) {
        const modalClose = findFirstVisible([
            'button[aria-label*="关闭"]',
            'button[aria-label*="Close"]',
            'button[class*="close"]',
        ], marketModal);
        if (modalClose) {
            modalClose.click();
        }
        else {
            dispatchEscape();
        }
        return true;
    }
    if (marketRoot.getAttribute('data-dsh-market-fullscreen') === 'true') {
        const exitFullscreenBtn = findFirstVisible([
            'button[class*="themeFullscreenBtn"][aria-pressed="true"]',
            'button[class*="themeFullscreenBtn"]',
        ], marketRoot);
        if (exitFullscreenBtn) {
            exitFullscreenBtn.click();
            return true;
        }
    }
    return false;
}
/**
 * 全面屏手势响应核心：根据当前顶层页面自动触发对应退出动作
 *
 * @param ctx 插件上下文（可选）
 * @returns
 *  - true: 消费了返回手势（关闭了设置/抽屉/文件栏/插件页/自动化任务等）
 *  - 'none': 处于底层的【普通对话页】，不工作
 */
function triggerMobileBack(ctx) {
    // =========================================================================
    // 0. 最顶层图片灯箱（如 dshmarket 通过 createPortal 挂在 body 下的预览层）
    // =========================================================================
    const lightboxCloseBtn = findFirstVisible(['button[class*="lightboxClose"]']);
    if (lightboxCloseBtn) {
        lightboxCloseBtn.click();
        return true;
    }
    // =========================================================================
    // 1. 检测【设置页 / 模态框】是否处于最上层
    // =========================================================================
    const settingsModal = document.querySelector('[data-shortcut-modal="settings"], [role="dialog"][data-shortcut-modal="settings"], [data-shortcut-modal="shortcuts"]');
    if (settingsModal && isElementVisible(settingsModal)) {
        // 若设置页内嵌的插件市场打开了确认弹窗或主题全屏预览，先退出市场子层
        const embeddedMarketInSettings = findFirstVisible(['[data-dsh-market-root]'], settingsModal);
        if (embeddedMarketInSettings && closeMarketSublayer(embeddedMarketInSettings)) {
            return true;
        }
        // 优先检测设置弹窗内部是否处于二级子页面（如具体插件的配置表单、面包屑返回）
        const settingsSubBack = findFirstBackButton([
            'button[class*="crumb"]',
            'button[class*="back"]',
            'button[aria-label*="返回"]',
            'button[aria-label*="Back"]',
            '[class*="detailTop"] > button',
        ], settingsModal);
        if (settingsSubBack) {
            settingsSubBack.click();
            return true;
        }
        closeSettingsModal();
        return true;
    }
    const genericModal = document.querySelector('[role="dialog"][aria-modal="true"]');
    if (genericModal && isElementVisible(genericModal) && !genericModal.querySelector('[data-dsh-market-root]')) {
        dispatchEscape();
        return true;
    }
    // =========================================================================
    // 2. 检测【左侧会话抽屉】是否处于最上层
    // （同时兼顾 frame 属性与原生 sidebarCol 可见性）
    // =========================================================================
    const frame = (0, frame_ts_1.getFrame)();
    const hasCollapsedAttr = frame ? frame.hasAttribute('data-sidebar-collapsed') : true;
    const drawerEl = document.querySelector('[class*="sidebarCol"]');
    let drawerVisible = false;
    if (drawerEl) {
        const cs = getComputedStyle(drawerEl);
        drawerVisible = cs.display !== 'none' && cs.visibility !== 'hidden' && cs.transform === 'none';
    }
    if ((frame && !hasCollapsedAttr) || drawerVisible) {
        closeLeftDrawerAnimated(ctx);
        return true;
    }
    // =========================================================================
    // 3. 检测【右侧文件栏 / 侧边栏】是否处于最上层
    // =========================================================================
    const openRightPanel = document.querySelector('[data-sidebar-right-panel][data-sidebar-right-open], [data-sidebar-right-open]');
    if (openRightPanel) {
        const cs = getComputedStyle(openRightPanel);
        const rect = openRightPanel.getBoundingClientRect();
        const inViewport = (rect.width > 0 && rect.right > 0 && rect.left < window.innerWidth) ||
            openRightPanel.offsetWidth > 0;
        const isVisible = cs.display !== 'none' && cs.visibility !== 'hidden';
        if (isVisible && inViewport) {
            closeRightSidebarAnimated();
            return true;
        }
    }
    if (frame?.hasAttribute('data-aionui-explorer-open')) {
        frame.removeAttribute('data-aionui-explorer-open');
        return true;
    }
    // =========================================================================
    // 4. 检测【插件市场 / 插件管理 / 全局主面板】是否处于最上层
    // =========================================================================
    // 4.1 插件市场 (dsh-market)
    const marketRoot = findFirstVisible(['[data-dsh-market-root]']);
    if (marketRoot) {
        // 先关闭市场内部打开的模态子弹层或主题全屏预览
        if (closeMarketSublayer(marketRoot)) {
            return true;
        }
        // 侧边栏全局面板 / 内置插件页标签中的插件市场与内置插件管理走同一套面板机制：
        // 页面头部无关闭按钮，Escape 也无效；必须调用 ctx.layout.selectPanel(null) 退出，
        // 不能再盲点页面内第一个带 SVG 图标的按钮。
        const isEmbeddedMarket = typeof marketRoot.closest === 'function'
            && Boolean(marketRoot.closest('[data-global-panel], [data-plugin-panel]'));
        if (isEmbeddedMarket) {
            exitGlobalPanel(ctx);
            return true;
        }
        // 兼容旧版独立弹层形态的插件市场
        const detailBackBtn = findFirstBackButton([
            'button[class*="back"]',
            'button[aria-label*="返回"]',
            'button[title*="返回"]',
            '[class*="detail"] button[class*="close"]',
            '[class*="detail"] button:has(svg)',
        ], marketRoot);
        if (detailBackBtn) {
            detailBackBtn.click();
            return true;
        }
        const marketCloseBtn = findFirstVisible([
            'button[aria-label*="关闭"]',
            'button[aria-label*="Close"]',
            'button[class*="close"]',
            'button:has(svg)',
        ], marketRoot);
        if (marketCloseBtn) {
            marketCloseBtn.click();
        }
        else {
            dispatchEscape();
        }
        return true;
    }
    // 4.2 插件管理器面板（包含官方 [data-plugin-panel] 及侧边栏激活的全局面板）
    const pluginPanel = findFirstVisible(['section[data-plugin-panel]', '[data-plugin-panel]']);
    const hasGlobalPanel = findFirstVisible([
        '[class*="panelRow"][aria-current="page"]',
        '[data-global-panel]',
    ]) !== null;
    if (pluginPanel || hasGlobalPanel) {
        // 按层级优先级顺序查找真实可见的返回按钮，避免：
        // 1) DSH 0.4.0 窄屏隐藏的 detailPane[hidden] 中残留按钮被误点导致列表页无法退出；
        // 2) 单条 querySelector 按 DOM 顺序先命中 mobileBar，跳过 RowDetail / returnCrumb 等更深子页。
        const subpageBackBtn = findFirstBackButton([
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
        ]);
        if (subpageBackBtn) {
            subpageBackBtn.click();
            return true;
        }
        // 只有在确认没有二级返回按钮（确实处于插件列表主页）时，才退出整个插件面板返回会话
        exitGlobalPanel(ctx);
        return true;
    }
    // =========================================================================
    // 5. 检测【自动化任务页 / Taskboard】是否处于最上层
    // =========================================================================
    const isTaskboardActive = document.documentElement.hasAttribute('data-dsh-taskboard-active')
        || document.querySelector('[data-dsh-taskboard-board]') !== null;
    if (isTaskboardActive) {
        const taskboardExitBtn = document.querySelector('[data-dsh-taskboard-board] button[class*="close"], [data-dsh-taskboard-board] button[class*="exit"], [data-mobile-nav="fab"]');
        if (taskboardExitBtn) {
            taskboardExitBtn.click();
        }
        else {
            window.history.back();
        }
        return true;
    }
    // =========================================================================
    // 6. 处于底层的【普通对话页】
    // =========================================================================
    return 'none';
}
/**
 * 安装全面屏手势分发器
 * 注意：必须无条件直绑 window，严禁套在 MOBILE_QUERY 媒体查询门控中！
 */
function installMobileBackDispatcher(ctx) {
    const boundTrigger = () => triggerMobileBack(ctx);
    // 1. 无条件立即挂载在 window 上，保证 WebView 随时可调
    if (typeof window !== 'undefined') {
        ;
        window.triggerMobileBack = boundTrigger;
        window.__dshTriggerMobileBack = boundTrigger;
    }
    // 2. 挂载到 ctx.effect 生命周期中进行卸载管理
    ctx.effect(() => {
        return () => {
            if (typeof window !== 'undefined') {
                if (window.triggerMobileBack === boundTrigger) {
                    delete window.triggerMobileBack;
                }
                if (window.__dshTriggerMobileBack === boundTrigger) {
                    delete window.__dshTriggerMobileBack;
                }
            }
        };
    }, 'dsh-quickchat-gesture: mobile back dispatcher');
}

};
__modules["index.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.installMobileBackDispatcher = exports.triggerMobileBack = exports.inject = void 0;
exports.apply = apply;
const mobile_back_dispatcher_ts_1 = require("./effects/mobile-back-dispatcher.js");
/** 声明 Cordis 客户端服务依赖（侧边栏开关需要调用 ctx.layout.toggleSidebar） */
exports.inject = ['layout'];
/**
 * 移动端全面屏手势与侧滑返回分发中枢入口：
 * 挂载 triggerMobileBack 全局调度函数（无门控直绑 window，WebView 可随时调用）
 */
function apply(ctx) {
    (0, mobile_back_dispatcher_ts_1.installMobileBackDispatcher)(ctx);
    // 连接服务缺失时仍保留手势分发；由旧版网页自己的连接循环恢复。
    ctx.inject(['connection'], (scope) => {
        const connection = scope.get('connection');
        scope.effect(() => {
            if (typeof window === 'undefined')
                return;
            const page = window;
            // 飞行模式或未连接外网时，本机 127.0.0.1 仍可访问。
            const canResume = () => connection.isLoopback || window.navigator?.onLine !== false;
            // APK 负责关闭本页的 remote.mux。这里暂停 Connection 自己的重试循环。
            let resumeWatch;
            const onBackground = () => {
                if (resumeWatch)
                    return;
                // Gateway 可能在插件之后才启动监听，真实网络切换也可能重新触发 connecting。
                // 等状态发布结束再同步，避免在 Connection 的回调中重入。
                resumeWatch = connection.state.subscribe(() => {
                    if (connection.state.getSnapshot() === 'disconnected')
                        return;
                    queueMicrotask(() => {
                        if (resumeWatch && connection.state.getSnapshot() !== 'disconnected') {
                            window.dispatchEvent(new Event('offline'));
                        }
                    });
                });
                window.dispatchEvent(new Event('offline'));
            };
            const onForeground = () => {
                if (page.__dshaQuickChatBackground === true)
                    return;
                if (resumeWatch) {
                    resumeWatch();
                    resumeWatch = undefined;
                    if (!canResume())
                        return;
                    window.dispatchEvent(new Event('online'));
                    // 跳过首次重试退避，不重载页面或重新登录。
                    connection.reconnect();
                    return;
                }
                // connecting 包含正在握手和退避重试；不要打断已有连接或重试。
                if (canResume() && connection.state.getSnapshot() === 'disconnected') {
                    connection.reconnect();
                }
            };
            window.addEventListener('dsha:background', onBackground);
            window.addEventListener('dsha:foreground', onForeground);
            if (page.__dshaQuickChatBackground === true)
                onBackground();
            return () => {
                window.removeEventListener('dsha:background', onBackground);
                window.removeEventListener('dsha:foreground', onForeground);
                if (resumeWatch) {
                    resumeWatch();
                    resumeWatch = undefined;
                    if (canResume())
                        window.dispatchEvent(new Event('online'));
                }
            };
        }, 'dsh-quickchat-gesture: QuickChat background connection lifecycle');
    });
}
var mobile_back_dispatcher_ts_2 = require("./effects/mobile-back-dispatcher.js");
Object.defineProperty(exports, "triggerMobileBack", { enumerable: true, get: function () { return mobile_back_dispatcher_ts_2.triggerMobileBack; } });
Object.defineProperty(exports, "installMobileBackDispatcher", { enumerable: true, get: function () { return mobile_back_dispatcher_ts_2.installMobileBackDispatcher; } });

};
var __cache = {};
function __localRequire(id) {
  if (id.charCodeAt(0) !== 46) return require(id);
  id = id.slice(2);
  var cached = __cache[id];
  if (cached) return cached.exports;
  var module = { exports: {} };
  __cache[id] = module;
  __modules[id](__localRequire, module, module.exports);
  return module.exports;
}
var module = { exports: {} };
__modules["index.js"](__localRequire, module, module.exports);
return module.exports; } });
