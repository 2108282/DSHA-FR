window.__ModuleLoader__.load({ id: "dsh-mobile-lite", factory: (require) => {
const __DSH_MOBILE_LITE_VERSION__ = "1.0.16";
var __modules = {};
__modules["effects/phone-chrome.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.MOBILE_QUERY = void 0;
exports.isMobileViewport = isMobileViewport;
exports.findFrame = findFrame;
exports.getFrame = getFrame;
exports.ensureFrameMarker = ensureFrameMarker;
exports.installMobileEffect = installMobileEffect;
/**
 * 移动端/触屏断点检测：
 * 视口宽度 < 1024px 且主输入为粗指针 (触屏设备 / DSHA 原生环境)
 */
exports.MOBILE_QUERY = '(max-width: 1023px) and (pointer: coarse)';
/**
 * 检查当前视口是否匹配移动端
 */
function isMobileViewport() {
    return typeof window !== 'undefined' && window.matchMedia(exports.MOBILE_QUERY).matches;
}
/**
 * 获取 AppFrame 外壳根节点：
 * 依次尝试插件打标的选择器、shell.overlay 父节点、以及带有 sidebarCol 的类名匹配。
 */
function findFrame() {
    const overlay = document.querySelector('[data-shell-overlay]');
    if (overlay?.parentElement)
        return overlay.parentElement;
    return document.querySelector('[data-mobile-nav="frame"], [class*="pI_x6G_frame"], [class*="frame"]:has(> [class*="sidebarCol"]), [class*="frame"]:has(> [data-pane="sidebar"])');
}
function getFrame() {
    return document.querySelector('[data-mobile-nav="frame"]') ?? findFrame();
}
/**
 * 确保外壳打上移动端标记，随时可重入
 */
function ensureFrameMarker() {
    if (!isMobileViewport())
        return null;
    const frame = getFrame();
    if (frame !== null && !frame.hasAttribute('data-mobile-nav')) {
        frame.setAttribute('data-mobile-nav', 'frame');
    }
    return frame;
}
/**
 * 移动端专属副作用生命周期挂载器：
 * 1. 响应式监听 matchMedia 状态变化；
 * 2. 匹配移动端时自动给 frame 注入 [data-mobile-nav="frame"]，使紧凑化 CSS 生效；
 * 3. 首帧若未渲染完成则通过轮询与监听确保标记注入；
 * 4. 挂载子任务并绑定清理回调。
 */
function installMobileEffect(ctx, label, install, query = exports.MOBILE_QUERY) {
    ctx.effect(() => {
        const narrow = window.matchMedia(query);
        let cleanup;
        let pollCount = 0;
        let pollId = null;
        const arm = () => {
            cleanup?.();
            if (pollId !== null) {
                cancelAnimationFrame(pollId);
                pollId = null;
            }
            if (narrow.matches) {
                ensureFrameMarker();
                // 若首帧 React 尚未挂载 frame，连续在接下来的几帧持续尝试
                const tryArmFrame = () => {
                    if (!narrow.matches)
                        return;
                    const frame = ensureFrameMarker();
                    if (frame === null && pollCount < 30) {
                        pollCount++;
                        pollId = requestAnimationFrame(tryArmFrame);
                    }
                    else {
                        pollId = null;
                    }
                };
                tryArmFrame();
                cleanup = install(narrow);
            }
            else {
                getFrame()?.removeAttribute('data-mobile-nav');
                cleanup = undefined;
            }
        };
        arm();
        narrow.addEventListener('change', arm);
        return () => {
            narrow.removeEventListener('change', arm);
            if (pollId !== null)
                cancelAnimationFrame(pollId);
            cleanup?.();
            getFrame()?.removeAttribute('data-mobile-nav');
        };
    }, label);
}

};
__modules["effects/stats-line.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.statsAnchorAlive = statsAnchorAlive;
exports.createStatsLineTask = createStatsLineTask;
const phone_chrome_ts_1 = require("./effects/phone-chrome.js");
// The official conversation status row (turns / steps / LLM time / TTFT /
// cache) has a hashed class, so the stylesheet cannot target it directly.
// Mark the exact row on narrow screens by text: a [class*=_root] that
// carries the metrics text and no composer input (textarea or the
// data-composer-input Lexical node; the composer card also ends in
// _root and can mention turns in its model line). The CSS then lays the
// marked row out as ONE horizontally scrolling line with every metric
// reachable.
// Fast-path predicate: is the previously marked strip still alive in place?
// Re-verifying one anchor per flush is O(1); the full-tree hunt in mark()
// grows with the conversation and runs on every streaming token.
function statsAnchorAlive(el) {
    if (el === null || !el.isConnected)
        return false;
    if (el.closest('[data-phase]') === null)
        return false;
    // The strip must stay inside the composer stack, but it need not be a
    // DIRECT child of it: 0.1.5 nests the status row (bOPqQW_root) under the
    // composer card wrapper (uV2eYG_root), so the marked element sits one level
    // deeper than on rc.2 hosts. Ancestry is still the right test — only the
    // marker's own subtree position changed, not its container relationship.
    return el.closest('[class*="_composerStack"]') !== null;
}
function createStatsLineTask() {
    // React-owned nodes must never be relocated (issue #104): on unmount React
    // calls parent.removeChild(child) against the parent it rendered the node
    // into, so a node this task moved makes that throw NotFoundError and the
    // SlotErrorBoundary blanks the whole composer slot until a reload. The
    // offline-reconnect rebuild hits exactly this path. Modern dock items
    // therefore stay in place and only receive grid markers. The legacy TPS
    // readout still overlays a plugin-owned placeholder without moving nodes;
    // its coordinates refresh on viewport resize (including the keyboard).
    // The overlay must resolve against a positioned ancestor. The host rarely
    // positions these containers, so mark the expected one (CSS sets
    // position: relative for the marker, without !important so host styles stay
    // in charge) and let placeOverlay walk to whichever ancestor actually ends
    // up positioned — the math is self-consistent with any container.
    const ensurePositioned = (el, marker) => {
        if (getComputedStyle(el).position === 'static')
            el.setAttribute('data-mobile-nav', marker);
    };
    const positionedAncestor = (el) => {
        for (let node = el.parentElement; node !== null; node = node.parentElement) {
            if (getComputedStyle(node).position !== 'static')
                return node;
        }
        return null;
    };
    const placeOverlay = (host, reserve) => {
        const container = positionedAncestor(host);
        if (container === null)
            return;
        const box = reserve.getBoundingClientRect();
        const base = container.getBoundingClientRect();
        const left = box.left - base.left - container.clientLeft;
        // Center the host on its slot vertically, not top-align it. Measured
        // 2026-09-29 (issue #140 acceptance): the 20px ring top-aligned on its
        // 16px reserve hung its center at y=793 while the neighbouring keys sit
        // at 789-791 — reported as「不与其他小UI对齐」. Centering is a no-op for
        // same-height overlays (the 0.1.5/0.1.6 TPS text) and aligns the ring
        // with the cluster. hostRect is read BEFORE the style write below; its
        // height does not depend on top/left, so the math is stable across flushes.
        const hostRect = host.getBoundingClientRect();
        const top = box.top - base.top - container.clientTop - (hostRect.height - box.height) / 2;
        const styled = host;
        if (styled.style.left !== `${left}px`)
            styled.style.left = `${left}px`;
        if (styled.style.top !== `${top}px`)
            styled.style.top = `${top}px`;
    };
    // The composer root renders the TPS readout ("TPS 89.4 tok/s") as its own
    // row BELOW the status strip; fold it into the strip so every metric sits
    // on one line. Idempotent: the placeholder's text mirrors the readout and
    // the readout itself is overlaid on the placeholder's box.
    const moveTps = (stats) => {
        const stack = stats.closest('[class*="_composerStack"]');
        if (stack === null)
            return;
        let reserve = stats.querySelector(':scope > [data-mobile-nav="stats-tps-reserve"]');
        for (const el of stack.querySelectorAll('div')) {
            const text = (el.textContent ?? '').trim();
            if (!/^TPS\s+\d/.test(text))
                continue;
            if (el.children.length > 0)
                continue;
            if (el.getAttribute('data-mobile-nav') === 'stats-tps')
                continue;
            if (reserve === null) {
                reserve = document.createElement('span');
                reserve.setAttribute('data-mobile-nav', 'stats-tps-reserve');
                reserve.setAttribute('aria-hidden', 'true');
                stats.appendChild(reserve);
            }
            const live = el.textContent ?? '';
            if (reserve.textContent !== live)
                reserve.textContent = live;
            el.setAttribute('data-mobile-nav', 'stats-tps');
            const tpsRow = el.parentElement;
            if (tpsRow === null)
                continue;
            ensurePositioned(tpsRow, 'stats-tps-row');
            placeOverlay(el, reserve);
            // The strip's last child is the flex shrink group: mirror whatever
            // width the placeholder settled on so the overlay clips with the same
            // ellipsis instead of overlapping the neighbouring group.
            const width = reserve.getBoundingClientRect().width;
            const styled = el;
            if (styled.style.maxWidth !== `${width}px`)
                styled.style.maxWidth = `${width}px`;
            return;
        }
    };
    // Only annotate grid items; keep React's parent/child relationships intact.
    // The host's list slot holds activity / usage / extensions. ContextMeter is
    // a separate direct child AFTER that slot, never a descendant of an extension.
    const dockMarkers = new Map();
    const itemMarkers = new Map();
    const ringMarkers = new Map();
    const syncMarkers = (attribute, current, next) => {
        for (const [el, value] of current) {
            if (!next.has(el) && el.getAttribute(attribute) === value)
                el.removeAttribute(attribute);
        }
        current.clear();
        for (const [el, value] of next) {
            if (el.getAttribute(attribute) !== value)
                el.setAttribute(attribute, value);
            current.set(el, value);
        }
    };
    const markDockLayout = () => {
        const docks = new Map();
        const items = new Map();
        const rings = new Map();
        const stack = document.querySelector('[class*="_composerStack"]');
        if ((0, phone_chrome_ts_1.isMobileViewport)() && stack !== null) {
            for (const dock of stack.querySelectorAll('[data-composer-dock]')) {
                const slot = dock.querySelector(':scope > [data-slot="conversation.composer.dock"]');
                if (slot === null)
                    continue;
                docks.set(dock, '');
                const markItem = (el) => {
                    // Transparent slot-entry wrappers generate no grid box. Do not
                    // descend into a contribution's own flex/grid layout or popover.
                    if (getComputedStyle(el).display === 'contents') {
                        for (const child of el.children)
                            markItem(child);
                        return;
                    }
                    const stat = el.getAttribute('data-composer-stat');
                    items.set(el, stat === 'activity' || stat === 'usage' ? stat : 'extension');
                };
                for (const child of slot.children)
                    markItem(child);
                for (const child of dock.children) {
                    if (child === slot)
                        continue;
                    // Match the host ContextMeter's exact structural seat and reading,
                    // not arbitrary circle/percent widgets anywhere under the composer.
                    const button = child.matches('span')
                        ? child.querySelector('button[aria-haspopup="dialog"]')
                        : null;
                    const svg = button?.querySelector(':scope > svg[viewBox="0 0 14 14"]');
                    const isRing = svg?.querySelectorAll(':scope > circle').length === 2 &&
                        /^\d+(?:\.\d+)?%$/.test((button?.textContent ?? '').trim());
                    items.set(child, isRing ? 'ring' : 'extension');
                    if (isRing)
                        rings.set(child, 'stats-ring');
                }
            }
        }
        syncMarkers('data-mobile-stats-grid', dockMarkers, docks);
        syncMarkers('data-mobile-dock-item', itemMarkers, items);
        syncMarkers('data-mobile-nav', ringMarkers, rings);
        return docks.size > 0;
    };
    // 精简与规整统计胶囊文本：隐藏 · 分隔符后确保段落之间有正常空格，并将 "缓存命中" 精简为 "命中"
    const compactStatsText = () => {
        if (!(0, phone_chrome_ts_1.isMobileViewport)())
            return;
        const stack = document.querySelector('[class*="_composerStack"]');
        if (stack === null)
            return;
        for (const statKey of ['activity', 'usage']) {
            const pill = stack.querySelector(`[data-composer-stat="${statKey}"]`);
            if (pill === null)
                continue;
            const label = pill.querySelector('[class*="_label"]') ?? pill.querySelector('button');
            if (label === null)
                continue;
            const children = [...label.childNodes];
            // 如果存在 _sep 分隔符且后方有第二段文字，确保前半段文字末尾有一个正常空格
            if (children.length >= 3) {
                const first = children[0];
                if (first.nodeType === Node.TEXT_NODE && first.nodeValue && !first.nodeValue.endsWith(' ')) {
                    first.nodeValue = `${first.nodeValue.trimEnd()} `;
                }
            }
            if (statKey === 'usage') {
                const walker = document.createTreeWalker(pill, NodeFilter.SHOW_TEXT);
                let node;
                while ((node = walker.nextNode())) {
                    if (node.nodeValue && node.nodeValue.includes('缓存命中')) {
                        node.nodeValue = node.nodeValue.replace(/缓存命中/g, '命中');
                    }
                }
            }
        }
    };
    let viewportHandler = null;
    const relayout = () => mark();
    // Observe only the composer stack, never the streaming message tree.
    // Rebind when the stack changes, even when the modern dock has no legacy
    // stats anchor (session switch, initial async mount, offline reconnect).
    let scopeObserver = null;
    let observedStack = null;
    let rafId = null;
    const SELF_SELECTOR = '[data-mobile-nav="stats-ring"], [data-mobile-nav="stats-tps"], [data-mobile-nav="stats-ring-reserve"], [data-mobile-nav="stats-tps-reserve"]';
    const scheduleMark = () => {
        if (rafId !== null)
            return;
        rafId = requestAnimationFrame(() => {
            rafId = null;
            mark();
        });
    };
    const attachScope = () => {
        const stack = document.querySelector('[class*="_composerStack"]');
        if (stack === observedStack)
            return;
        scopeObserver?.disconnect();
        observedStack = stack;
        if (stack === null)
            return;
        if (scopeObserver === null) {
            scopeObserver = new MutationObserver((records) => {
                // Overlay/reserve writes must not echo back into mark(). Marker
                // attributes are not observed, so the grid never wakes itself up.
                for (const record of records) {
                    const el = record.target instanceof Element ? record.target : record.target.parentElement;
                    if (el !== null && el.closest(SELF_SELECTOR) !== null)
                        continue;
                    scheduleMark();
                    return;
                }
            });
        }
        scopeObserver.observe(stack, { childList: true, subtree: true, characterData: true });
    };
    let reanchorId = null;
    // Keep the existing idle re-anchor for stack replacement; modern docks only
    // visit their few layout items, without a legacy composer-wide root scan.
    const reanchor = () => mark();
    const mark = () => {
        if (!(0, phone_chrome_ts_1.isMobileViewport)())
            return;
        (0, phone_chrome_ts_1.ensureFrameMarker)();
        // Keyboard open/close and viewport rotations relayout the composer without
        // any DOM mutation, so legacy TPS overlays need a resize channel.
        if (viewportHandler === null) {
            viewportHandler = relayout;
            window.addEventListener('resize', relayout);
            window.visualViewport?.addEventListener('resize', relayout);
        }
        attachScope();
        const hasDock = markDockLayout();
        compactStatsText();
        if (hasDock)
            return;
        // Fast path for the legacy status strip. Modern dock pills must never be
        // mistaken for that strip (nor should an extension mentioning steps).
        const anchor = document.querySelector('[data-mobile-nav="stats"]');
        if (anchor !== null && statsAnchorAlive(anchor)) {
            moveTps(anchor);
            return;
        }
        anchor?.removeAttribute('data-mobile-nav');
        // Scope decision: the status row is a DESCENDANT of the composer stack,
        // not necessarily its child. On rc.2 hosts it is a direct child (its own
        // `_root`); on 0.1.5 the composer card wrapper (uV2eYG_root) sits between
        // the stack and the row (bOPqQW_root), so requiring a direct child made
        // the hunt permanently miss and the strip was never marked (measured: row
        // present at 16,814 carrying "8 turns 582 steps · 103 tok/s" while
        // [data-mobile-nav="stats"] was absent). Body blocks outside the stack are
        // still skipped by the containment test below.
        const stack = document.querySelector('[class*="_composerStack"]');
        if (stack === null)
            return;
        for (const root of stack.querySelectorAll('[data-composer-stats], [class*="_root"]')) {
            // The status row lives inside the composer stack. The query is already
            // scoped to the stack, so every candidate is inside it by construction —
            // message-area blocks that mention turns/steps never enter this loop. (A
            // `stack.contains(root)` guard stood here and its comment claimed to skip
            // those blocks; it was unreachable.)
            // The todo plan strip also lives in the composer stack and its root
            // ends in _root. Its items may legitimately contain "步"/"steps" in
            // their text, so never mistake it (or any interactive dock panel)
            // for the stats strip.
            if (root.matches('[data-testid="todo-panel"]'))
                continue;
            // Dock panels are skipped by never marking a candidate whose buttons are
            // actionable controls. 0.1.5 renders the status row ITSELF as two
            // popover buttons (bOPqQW_pill, aria-haspopup="dialog"), so an
            // "any button" guard excluded the one row this task exists to mark
            // (measured: bOPqQW_root rejected solely by hasButton, marker count 0).
            // Every popover button counts as a status widget: the composer's real
            // controls (model bar, context meter) carry no metrics text and are
            // filtered by the text test above, and a panel with an actionable button
            // still fails here.
            const buttons = root.querySelectorAll('button');
            if (buttons.length > 0 && ![...buttons].every((button) => button.getAttribute('aria-haspopup') !== null))
                continue;
            const text = root.textContent ?? '';
            if (!/(turns|steps|\bLLM\b|轮|步)/.test(text))
                continue;
            // Composer card must never be mistaken for the status strip; exclude
            // its input region across both composer DOMs (textarea / Lexical
            // contentEditable marked data-composer-input).
            if (root.querySelector('textarea, [data-composer-input]') !== null)
                continue;
            root.setAttribute('data-mobile-nav', 'stats');
            moveTps(root);
            return;
        }
    };
    // Scope decision: the TPS readout updates are childList/characterData text
    // mutations inside the composer stack, so this task can only wake on the
    // tree key. This fork's reconciler never notes '*' (see attachScope above),
    // so the task carries its own scoped observer plus an idle re-anchor; the
    // expensive composer-stack scan still only runs when the anchor is stale.
    let started = false;
    return {
        name: 'stats-line',
        scopes: ['*'],
        ensure: () => {
            attachScope();
            if (!started) {
                started = true;
                reanchorId = setInterval(reanchor, 350);
            }
            mark();
        },
        dispose: () => {
            // Hand the official layout back: drop every marker (the strip loses its
            // one-line layout, the TPS overlay returns to static flow) and remove
            // the plugin-owned placeholders.
            if (viewportHandler !== null) {
                window.removeEventListener('resize', viewportHandler);
                window.visualViewport?.removeEventListener('resize', viewportHandler);
                viewportHandler = null;
            }
            if (rafId !== null) {
                cancelAnimationFrame(rafId);
                rafId = null;
            }
            if (reanchorId !== null) {
                clearInterval(reanchorId);
                reanchorId = null;
            }
            scopeObserver?.disconnect();
            scopeObserver = null;
            observedStack = null;
            started = false;
            syncMarkers('data-mobile-stats-grid', dockMarkers, new Map());
            syncMarkers('data-mobile-dock-item', itemMarkers, new Map());
            syncMarkers('data-mobile-nav', ringMarkers, new Map());
            for (const el of document.querySelectorAll('[data-mobile-nav="stats-tps"]')) {
                const styled = el;
                styled.style.left = '';
                styled.style.top = '';
                styled.style.maxWidth = '';
                styled.style.position = '';
            }
            for (const key of ['stats', 'stats-ring', 'stats-ring-dock', 'stats-tps', 'stats-tps-row']) {
                for (const el of document.querySelectorAll(`[data-mobile-nav="${key}"]`)) {
                    el.removeAttribute('data-mobile-nav');
                }
            }
            for (const el of document.querySelectorAll('[data-mobile-nav="stats-ring-reserve"], [data-mobile-nav="stats-tps-reserve"]')) {
                el.remove();
            }
        },
    };
}

};
__modules["effects/gesture-guard.js"] = function (require, module, exports) {
"use strict";
/**
 * Gesture-consumption contract between the sidebar swipe layer and every
 * other document-level listener that would otherwise treat the release as a
 * plain tap (the overlay's drawer-close click/pointerup handlers and the
 * FAB / backdrop element listeners).
 *
 * Two independent signals, because they answer questions at different times:
 * - the axis-lock flag (`markStrokeLocked` at tryLock, i.e. during
 *   pointermove) tells a host handler running EARLIER in the same release
 *   event's capture phase that this pointerup is a swipe release, not a tap;
 * - the consume marks (`markGestureConsumed` at the gesture layer's own
 *   pointerup, after classification) cover the events that come AFTER the
 *   release.
 *
 * When the gesture layer classifies a stroke as a real swipe it calls
 * `markGestureConsumed(target, windowMs, upTo)`; any later listener that
 * calls `consumeIfGestured(event)` on the same stroke returns true and bails
 * out, so a swipe can never toggle the drawer twice or navigate a session
 * row — including the synthetic click the browser dispatches after the
 * stroke (its target is the release point or an ancestor of it, which is why
 * the mark walks the ancestor chain up to `upTo`).
 *
 * Non-gesture taps leave both signals clear, so the host's own close / tap /
 * nav-arm logic keeps working untouched.
 */
Object.defineProperty(exports, "__esModule", { value: true });
exports.markStrokeLocked = markStrokeLocked;
exports.clearStrokeLocked = clearStrokeLocked;
exports.isStrokeLocked = isStrokeLocked;
exports.markGestureConsumed = markGestureConsumed;
exports.consumeIfGestured = consumeIfGestured;
exports.isGestureConsumed = isGestureConsumed;
/** Marked targets with their expiry timestamp (monotonic performance.now). */
const consumed = new Map();
/**
 * True while the live stroke is axis-locked horizontal. Unlike the consume
 * marks (written at the gesture layer's OWN pointerup, after
 * classification), this flag is written at tryLock time — during
 * pointermove, strictly before any pointerup can fire — so a host handler
 * registered earlier in the capture phase can consult it on the same
 * release event without losing the race (audit S0/S1, 2026-08-27): while
 * the flag is up, the pointerup it is seeing is a swipe release, never a
 * tap, classified or not.
 */
let strokeLocked = false;
/** Flag the live stroke as axis-locked horizontal (called by tryLock). */
function markStrokeLocked() {
    strokeLocked = true;
}
/** Clear the axis-lock flag (called by reset and on a new pointer epoch). */
function clearStrokeLocked() {
    strokeLocked = false;
}
/** True while a stroke is axis-locked horizontal (host handlers yield). */
function isStrokeLocked() {
    return strokeLocked;
}
/**
 * True when the value looks like a DOM node that can carry an ancestor
 * chain. Feature-detected (no `instanceof Element`) so the guard stays
 * importable and testable in non-DOM environments (node:test).
 */
function isElementLike(value) {
    return (typeof value === 'object' &&
        value !== null &&
        'parentElement' in value &&
        value.parentElement !== undefined);
}
/**
 * Register that the stroke ending on `target` is a gesture. The mark covers
 * `target` itself and every ancestor up to and including `upTo` (when given
 * and present in the chain), so a follow-up synthetic click — whose target
 * is usually an ancestor of the release point — is reported as consumed
 * too. Multiple marks accumulate independently and expire after `windowMs`.
 */
function markGestureConsumed(target, windowMs, upTo) {
    const until = performance.now() + windowMs;
    if (!isElementLike(target)) {
        consumed.set(target, until);
        return;
    }
    let el = target;
    while (el !== null) {
        consumed.set(el, until);
        if (el === upTo)
            break;
        el = isElementLike(el.parentElement) ? el.parentElement : null;
    }
}
/**
 * True when the event belongs to a stroke already marked as a gesture.
 * Matches the event target itself or any of its ancestors. Stale marks are
 * dropped lazily.
 */
function consumeIfGestured(event) {
    const now = performance.now();
    const target = event.target;
    if (!isElementLike(target)) {
        for (const [t, until] of consumed) {
            if (until <= now)
                consumed.delete(t);
        }
        return false;
    }
    let el = target;
    while (el !== null) {
        const until = consumed.get(el);
        if (until !== undefined) {
            if (until <= now) {
                consumed.delete(el);
            }
            else {
                return true;
            }
        }
        el = isElementLike(el.parentElement) ? el.parentElement : null;
    }
    return false;
}
/**
 * Test-only probe: true when a gesture mark is still live for the given
 * element (tests/sidebar-swipe.test.ts asserts expiry with it; production
 * code never calls it — the swipe layer gates on its own consumedEl
 * instead). Returns false for stale marks.
 */
function isGestureConsumed(target) {
    const until = consumed.get(target);
    if (until === undefined)
        return false;
    if (until <= performance.now()) {
        consumed.delete(target);
        return false;
    }
    return true;
}

};
__modules["effects/sidebar-swipe.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.startZonePxFor = startZonePxFor;
exports.classifySwipe = classifySwipe;
exports.classifyFilesSwipe = classifyFilesSwipe;
exports.slidingVelocity = slidingVelocity;
exports.hitTestStart = hitTestStart;
exports.filesZoneHit = filesZoneHit;
exports.openStateStartMode = openStateStartMode;
exports.followTranslate = followTranslate;
exports.followOpenTransform = followOpenTransform;
exports.findHorizontalScroller = findHorizontalScroller;
exports.selectionOwnsStroke = selectionOwnsStroke;
exports.closeDrawerAnimated = closeDrawerAnimated;
exports.installSidebarSwipe = installSidebarSwipe;
const phone_chrome_ts_1 = require("./effects/phone-chrome.js");
const gesture_guard_ts_1 = require("./effects/gesture-guard.js");
/**
 * Sidebar drawer swipe gestures (B 档 hybrid follow, per the 2026-08-29
 * controlled upgrade of docs/specs/2026-08-27-sidebar-swipe-gestures.md).
 *
 * Three gestures:
 * - edge swipe-in: the pointer goes down within the start zone (45% of the
 *   left edge) and the drawer is closed → the host state is flipped AT
 *   AXIS-LOCK (early commit) while the drawer is pinned in its closed slot,
 *   so the REAL open subtree mounts off-screen and then follows the finger
 *   out of the slot (see startFollow for why the flip has to come first);
 * - content swipe-toward-slot: the pointer goes down inside the open drawer
 *   and drags LEFT (LTR) → the drawer FOLLOWS the finger (inline translateX,
 *   transition:none) and releases into the host's transition;
 * - content swipe-out (legacy): drag RIGHT inside the open drawer → no
 *   follow (A 档 semantics preserved verbatim), release classifies.
 *
 * The release decision is UNCHANGED from A 档: classifySwipe (distance ratio
 * OR recent-window velocity) — after a follow stroke, dx IS the followed
 * position, so the same function decides complete vs spring-back. The commit
 * is still just `ctx.layout.toggleSidebar()`. The follow mechanics ride the
 * host transition instead of fighting it: during the stroke the drawer gets
 * inline `transition: none` + translateX; on release the inline styles are
 * dropped and the commit retargets the host transition IN THE SAME TASK (no
 * paint in between), so the drawer animates from the finger position to the
 * final state with zero custom animation code.
 *
 * Review constraints honored (spec 2026-08-27 second review): the backdrop
 * stays binary (appears at commit — never opacity-followed, 缺陷 2); a modal
 * rising mid-stroke reverts the drawer every move event (缺陷 1's per-frame
 * guard); the OPEN final state must end with transform:none (the containing
 * block invariant for fixed descendants) — a transitionend-free cleanup pair
 * (inline clear + host value) guarantees it because the host open rule is
 * transform:none. No gesture-layer DOM, no setPointerCapture. Zero transform
 * writes remain true for the LEGACY rightward-close path.
 *
 * Coexistence with the host's overlay interactions (document capture click /
 * pointerup) is two-layered via gesture-guard.ts: (1) tryLock publishes an
 * axis-lock flag the instant the stroke locks horizontal — during
 * pointermove, strictly before any pointerup — and the host handlers yield
 * on it first, because they are registered EARLIER and the post-release
 * consume marks do not exist yet on the stroke's own release event (audit
 * S0: the host toggled first and the gesture toggled back, net zero);
 * (2) a classified swipe additionally marks its target chain consumed so
 * the synthetic click after the stroke can never toggle twice or navigate
 * a row.
 */
/**
 * Start-zone width as a FRACTION of the viewport width: the pointer counts
 * as "from the left edge" anywhere inside the left (RTL: right) strip this
 * wide. The zone STAYS at 45% (2026-09-11 user decision): a brief seventh
 * pass shrank it to 0.25 for the draggable-widget conflict and was rolled
 * back the same day — the user keeps the "anywhere in the left half" feel
 * and the conflict is handled by yield signals instead (the
 * data-mobile-nav-dragging cooperation mark + the floating-widget positional
 * heuristic, see dragMarkYields/findFloatingWidget).
 * History of the constant: 24px (hotspot era) → 48px (third pass, fixed
 * "识别成对话内容滚动") → 96px (fourth pass — at that point the zone also
 * finally cleared Chrome Android's EDGE_WIDTH_DP=48dp history-navigation
 * trigger strip, whose strokes the browser claims and pointercancels; the
 * browser gesture itself is suppressed by the root overscroll-behavior-x:
 * none rule in layout.css.ts) → 0.45×viewport (fifth pass; brief 0.25
 * experiment rolled back) — this value.
 * Safety at this width: the release classification (0.16×w travel OR
 * 0.45px/ms velocity) still gates the commit, so widening cannot open on a
 * tap; vertical strokes reset at axis lock (≤8px of prevented movement) and
 * hand scrolling back; strokes beginning inside genuinely horizontally
 * scrollable containers are excluded from the zone entirely — see
 * findHorizontalScroller (at 45% the stats line / message code blocks sit
 * well inside the strip, so that guard is load-bearing).
 */
const START_ZONE_RATIO = 0.45;
/**
 * The zone in pixels for a given viewport width (pure, exported for the
 * decision-table tests). Rounded so the probe boundary assertions stay
 * integral (390px → Math.round(175.5) = 176).
 */
function startZonePxFor(viewportWidthPx, ratio = START_ZONE_RATIO) {
    return Math.round(viewportWidthPx * ratio);
}
/**
 * Axis-lock threshold: once the stroke's dominant axis has moved this far,
 * the axis is decided. Horizontal-dominant (|dx| > |dy|) locks the stroke
 * to X (a swipe); vertical-dominant abandons it to native scrolling.
 * Replaces the old 4px slop + 1.5× direction-bias pair — a 1.5× bias
 * rejected natural ~45° diagonal swipes (the other half of the
 * "识别成滚动" report). MUI uses a 3px uncertainty threshold; 8px is a
 * comfortable margin against tap jitter while still deciding in the first
 * ~16ms of movement.
 */
const LOCK_PX = 8;
/** Distance thresholds as a fraction of the viewport width.
 *  Second tuning pass (2026-08-27, "识别成滚动" feedback): 0.16 open = ~62px
 *  on a 390px phone, 0.13 close = ~51px. Keep the open threshold above the
 *  close threshold so an accidental reverse swipe cannot re-open. */
const OPEN_DISTANCE_RATIO = 0.16;
const CLOSE_DISTANCE_RATIO = 0.13;
/** Velocity window: most-recent-60ms instantaneous speed (end-segment slope). */
const VELOCITY_WINDOW_MS = 60;
/** px/ms speed thresholds for open / close (MUI uses 0.45). */
const OPEN_VELOCITY = 0.45;
const CLOSE_VELOCITY = 0.45;
/** Covers the .28s CSS transition; prevents reverse-gesture double-toggles. */
const COOLDOWN_MS = 350;
/** How long a consumed gesture mark stays live (covers the synthetic click).
 * Short by design: browsers dispatch the synthetic click within tens of ms,
 * while iOS shells suppress it entirely — a long window with no delivery
 * would let the marks swallow the user's next genuine tap (dead-tap bug).
 * When upTo is absent from the release chain (edge swipe-in releases over
 * the main content) the mark walk reaches the document root, so this short
 * window is also the bound on how long any tap can be suppressed. */
const CONSUME_WINDOW_MS = 300;
/**
 * Rightward travel (from the stroke start) that arms the OPEN follow, i.e.
 * flips the host state early so the real drawer subtree mounts. Slightly
 * above LOCK_PX so an 8px horizontal twitch inside the wide start zone does
 * not mount-and-unmount 389 nodes; small enough that the dead zone before
 * the drawer's edge appears is imperceptible.
 */
/** The open follow arms at the AXIS LOCK itself: tryLock already demanded
 * 8px of horizontal-dominant travel, so no extra twitch margin is needed —
 * every pixel between lock and arm was dead drag (user report 2026-08-29
 * 「右滑的过程中最开始有真空期,有一段卡的地方」). The release verdict still
 * decides the outcome, so arming early cannot commit a false open. */
const OPEN_FOLLOW_BASE_PCT = 101;
/**
 * Files-panel (host right sidebar) gesture constants — the right-edge mirror
 * of the drawer layer (spec 2026-09-13-files-swipe-gesture-design.md).
 *
 * FILES_ZONE_RATIO mirrors the drawer's START_ZONE_RATIO: a narrow strip
 * cannot be used because Chrome Android's history-nav edge strip (~48dp)
 * pointercancels strokes starting inside it — the same reason the drawer
 * zone grew to 45% of the viewport.
 */
const FILES_ZONE_RATIO = 0.45;
/**
 * Distance threshold as a fraction of the viewport width for BOTH files
 * directions (≈62px on a 390px phone). The drawer's separate close ratio
 * (0.13) exists because the close stroke follows into its slot; files
 * strokes have no follow, so one ratio serves both directions.
 */
const FILES_DISTANCE_RATIO = 0.16;
/** px/ms velocity threshold for both files directions (drawer parity). */
const FILES_VELOCITY = 0.45;
/** Pointer id we are tracking (multi-touch is ignored). */
let trackingPointer = 0;
/** True once the stroke is axis-locked (direction bias passed). */
let tracking = false;
/** Stroke samples (x + timestamp) for the recent-window velocity. */
let samples = [];
/** Stroke origin (for the direction-bias check). */
let startX = 0;
let startY = 0;
/** Drawer visibility at lock time. */
let lockDrawerOpen = false;
/** Expiry of the post-release cooldown (performance.now()). */
let cooldownUntil = 0;
/** Element whose stroke was marked consumed (null = no live mark). */
let consumedEl = null;
/**
 * Which gesture family owns the current stroke: 'drawer' = the sidebar
 * gestures (every pre-existing behavior, untouched); 'files' = the
 * right-edge files-panel gesture (no follow painting, host-panel commit).
 * Written by beginStroke only; a fresh beginStroke always routes it.
 */
let strokeMode = 'drawer';
/** Files-panel visibility at lock time (the mirror of lockDrawerOpen). */
let lockFilesOpen = false;
/**
 * The files-panel toggle injected at install (openFilesPanel: it toggles by
 * the host's own control state, so open and close share one function).
 * Module-level because endStroke is a module-level function; the default is
 * a no-op so the node:test suite can import the module without a DOM.
 */
let filesToggleFn = () => false;
/**
 * Pure decision: what does this stroke do, given the drawer state?
 * `dx`/`dy` are raw pointer deltas (RTL mirrors X through `rtl`), `velX` is
 * the raw recent-window X velocity. The stroke must be locked horizontal
 * (|dx| > |dy| and past the lock slop) and direction-consistent; then
 * distance OR velocity wins, with the drawer-state-specific threshold.
 */
function classifySwipe(t, m, rtl) {
    // RTL mirrors the X axis: a rightward stroke (positive dx in LTR) is
    // leftward in RTL. Normalize to the logical direction before judging.
    const dx = rtl ? -m.dx : m.dx;
    if (Math.abs(dx) <= t.lockPx)
        return 'none';
    if (Math.abs(dx) <= Math.abs(m.dy))
        return 'none';
    if (t.drawerOpen) {
        // BOTH horizontal directions close (2026-08-29 sixth round, user report
        // 「根本没法左滑关闭」). Leftward is the natural "push it back into its
        // slot" gesture — and the only one the follow animation actually paints
        // (followTranslate's close branch follows leftward), so refusing it made
        // the drawer track the finger and then spring back, i.e. the animation
        // promised a close the classifier would not honor. Rightward stays
        // accepted verbatim: four tuning rounds of muscle memory ride on it and
        // failure scenarios B0/B1/B2 assert it. Nothing else competes for a
        // horizontal stroke while the drawer is open, so accepting both costs no
        // ambiguity.
        const travel = Math.abs(dx);
        if (travel / t.viewportWidthPx >= t.closeDistanceRatio)
            return 'close';
        const velX = rtl ? -m.velX : m.velX;
        // A fling only counts when it agrees with the stroke's own direction
        // (same contradiction guard the open branch applies).
        if (velX > 0 !== dx > 0)
            return 'none';
        return Math.abs(velX) >= t.closeVelocity ? 'close' : 'none';
    }
    if (dx <= 0)
        return 'none';
    if (dx / t.viewportWidthPx >= t.openDistanceRatio)
        return 'open';
    const velX = rtl ? -m.velX : m.velX;
    return velX >= t.openVelocity ? 'open' : 'none';
}
/**
 * Pure decision for the FILES gesture (right-edge zone), the mirror twin of
 * classifySwipe. RTL mirrors the X axis exactly like classifySwipe. The
 * verdict space extends the drawer's with `files` (the files-panel commit:
 * open the panel on a leftward stroke when everything is closed, close it on
 * a rightward stroke when it is open):
 * - leftward-logical strokes only ever mean "open the panel" and fire ONLY
 *   when panel and drawer are BOTH closed — the panel would mount under the
 *   open drawer (z-1100) and be invisible, so the stroke is 'none' (the
 *   2026-09-13 narrowing: a leftward stroke NEVER collapses anything);
 * - rightward-logical strokes close the VISIBLE TOP: drawer open → 'close'
 *   (the animated commitFollowClose path, gated on the drawer's own
 *   distance/velocity thresholds so both families judge a stroke alike);
 *   else panel open → 'files'; else 'none'.
 */
function classifyFilesSwipe(t, m, rtl) {
    const dx = rtl ? -m.dx : m.dx;
    if (Math.abs(dx) <= t.lockPx)
        return 'none';
    if (Math.abs(dx) <= Math.abs(m.dy))
        return 'none';
    const velX = rtl ? -m.velX : m.velX;
    if (dx < 0) {
        if (t.panelOpen || t.drawerOpen)
            return 'none';
        if (-dx / t.viewportWidthPx >= t.distanceRatio)
            return 'files';
        // A fling only counts when it agrees with the stroke's own direction
        // (the same contradiction guard classifySwipe applies).
        if (velX > 0 !== dx > 0)
            return 'none';
        return -velX >= t.velocity ? 'files' : 'none';
    }
    if (t.drawerOpen) {
        // Same gates as the drawer family's close (classifySwipe), including its
        // CLOSE_DISTANCE_RATIO: this cell IS the drawer-close commit path, so the
        // two families must judge one physical stroke alike. Without the gate the
        // files zone's 45% reaches ~66px into the open drawer column at 390px,
        // where a thumb resting on a row drifts ~8px sideways while scrolling —
        // that closed the drawer AND consumed the tap. The leftward cell beside the
        // drawer is already 'none', so this is what makes the families agree.
        const closeRatio = t.drawerCloseDistanceRatio ?? t.distanceRatio;
        if (dx / t.viewportWidthPx >= closeRatio)
            return 'close';
        if (velX <= 0)
            return 'none';
        return velX >= t.velocity ? 'close' : 'none';
    }
    if (t.panelOpen) {
        if (dx / t.viewportWidthPx >= t.distanceRatio)
            return 'files';
        if (velX > 0 !== dx > 0)
            return 'none';
        return velX >= t.velocity ? 'files' : 'none';
    }
    return 'none';
}
/**
 * Recent-window instantaneous velocity (px/ms) from the tail of the last
 * `windowMs` milliseconds of samples, up to `now`. Sliding X per ms between
 * the LAST TWO in-window samples — the end-of-stroke slope — so a long slow
 * drag then a quick flick reports the flick, not the drag average. Samples
 * older than the window are ignored. Fewer than two in-window samples → 0.
 */
function slidingVelocity(samples, windowMs, now) {
    const cutoff = now - windowMs;
    const inWindow = samples.filter((s) => s.t >= cutoff);
    if (inWindow.length < 2)
        return 0;
    const a = inWindow[inWindow.length - 2];
    const b = inWindow[inWindow.length - 1];
    const dt = b.t - a.t;
    if (dt <= 0)
        return 0;
    return (b.x - a.x) / dt;
}
/**
 * Geometric start-hit test: the pointer went down in the left edge start
 * zone (when the drawer is closed) or inside the drawer content area (when
 * open). Pure and viewport-relative so it is unit-testable; the runtime
 * variant additionally checks the drawer geometry via the DOM.
 */
function hitTestStart(clientX, viewportWidthPx, rtl, t) {
    const edge = rtl ? viewportWidthPx - clientX : clientX;
    return edge >= 0 && edge <= t.startZonePx;
}
/**
 * Geometric start-hit test for the FILES gesture: the pointer went down in
 * the RIGHT edge zone (RTL: LEFT) — the exact mirror of hitTestStart. Pure
 * and viewport-relative.
 */
function filesZoneHit(clientX, viewportWidthPx, rtl, zonePx) {
    const edge = rtl ? clientX : viewportWidthPx - clientX;
    return edge >= 0 && edge <= zonePx;
}
/** Which gesture family owns a stroke that begins while the drawer is OPEN.
 * Inside the drawer body the drawer family always wins (owner's rule
 * 2026-09-17: the drawer's own surface must answer a leftward drag, whether or
 * not the viewport-ratio files zone overlaps it — at 390px that zone starts at
 * x=214, inside the 280px drawer); outside the body the right zone keeps its
 * files routing and its deliberate leftward 'none' verdict (2026-09-13
 * narrowing). */
function openStateStartMode(insideDrawer, inFilesZone) {
    return insideDrawer || !inFilesZone ? 'drawer' : 'files';
}
/**
 * Pure follow mapping (B 档): the translateX (px) to paint for a stroke
 * sample, or null when THIS sample has no follow. `closedTx` is the signed
 * closed-slot translateX (negative LTR, positive RTL — the drawer slides
 * off the anchored edge); `dx` is the RAW pointer delta; normalization
 * mirrors classifySwipe (`d = rtl ? -dx : dx`, rightward-logical positive =
 * toward open).
 *
 * Decision table (C3 hybrid, 2026-08-29 user decision):
 * - close stroke (drawer open): LEFTWARD-logical travel drags the drawer
 *   toward its closed slot, clamped at the slot; rightward-logical → null
 *   (the legacy A 档 close owns that direction — no follow, momentum-honest);
 * - open stroke (drawer closed): NOT used at runtime — the open direction
 *   follows through `followOpenTransform` instead, because its baseline has
 *   to stay a percentage across the subtree swap (see that function). The px
 *   mapping is kept pure and tested as the reference semantics;
 * - a zero closed slot (degenerate host without a closed transform) yields
 *   a constant 0 — the follow degrades to a no-op instead of inventing
 *   travel.
 */
function followTranslate(closedTx, dx, rtl, drawerOpen) {
    const dir = closedTx <= 0 ? -1 : 1;
    const slot = Math.abs(closedTx);
    const d = rtl ? -dx : dx;
    if (drawerOpen) {
        if (d >= 0)
            return null;
        // + 0 normalizes -0 (dir=-1 times a clamped 0) so strict equality in the
        // decision table and in probe comparisons sees a plain zero.
        return dir * Math.min(slot, -d) + 0;
    }
    if (d <= 0)
        return null;
    return dir * (slot - Math.min(slot, d)) + 0;
}
/**
 * Pure follow mapping for the OPEN direction (B 档, 2026-08-29 second pass).
 * Returns the CSS transform to paint for a stroke that has already
 * early-committed the host state, or null when this sample has no follow
 * (leftward-logical travel, i.e. pulled back past the stroke origin).
 *
 * The baseline is the host's own PERCENTAGE slot (`translateX(-110%)`), kept
 * symbolic on purpose: at arm time the element is still the ~206px collapsed
 * rail and a frame later React has swapped in the ~280px drawer. A px
 * baseline captured before the swap would leave the wider drawer 74px
 * off-position (its slot is -308px, not -227px); `-110%` re-resolves against
 * the element's current width on every frame, so the same declaration is
 * correct across the mount. `min()`/`max()` clamp the open end so overshoot
 * cannot drag the drawer past its resting position.
 */
function followOpenTransform(travelPx, rtl) {
    const t = rtl ? -travelPx : travelPx;
    if (t <= 0)
        return null;
    return rtl
        ? `translateX(max(0px, calc(${OPEN_FOLLOW_BASE_PCT}% - ${t}px)))`
        : `translateX(min(0px, calc(-${OPEN_FOLLOW_BASE_PCT}% + ${t}px)))`;
}
/**
 * Pure walk: the innermost element of the chain (self included) that is a
 * GENUINELY horizontally scrollable container — overflow-x auto/scroll AND
 * content actually overflowing (scrollWidth > clientWidth + 1; the +1
 * absorbs subpixel rounding). A stroke beginning inside one belongs to that
 * scroller: the browser claims the horizontal pan (pointercancel on real
 * devices) and the release classification must neither compete with it nor
 * preventDefault it away — prevention is what would break the strip's native
 * scrolling near the left edge once the start zone grew to 45% of the
 * viewport (the stats
 * line spans the full width; message code blocks are overflow-x:auto too).
 * CDP failure scenario C1 pins this contract. overflow-x:hidden/clip never
 * match: clipped content cannot pan, so a horizontal stroke there stays free
 * for the gesture layer.
 */
function findHorizontalScroller(node) {
    let cur = node;
    while (cur !== null) {
        if ((cur.overflowX === 'auto' || cur.overflowX === 'scroll') &&
            cur.scrollWidth > cur.clientWidth + 1) {
            return cur;
        }
        cur = cur.parent;
    }
    return null;
}
/** The open drawer element: sidebar column of the plugin frame. */
function findDrawer() {
    const frame = (0, phone_chrome_ts_1.getFrame)();
    if (frame === null)
        return null;
    return frame.querySelector('[class*="sidebarCol"]');
}
/** True when the drawer is currently open (per the collapsed marker). */
function drawerOpen() {
    const frame = (0, phone_chrome_ts_1.getFrame)();
    return frame !== null && !frame.hasAttribute('data-sidebar-collapsed');
}
/**
 * True when the host's right sidebar files panel is currently VISIBLE (any
 * form: fullscreen on phones, docked on tablets). Measured on 0.1.5: the
 * panel element is persistent — the closed fullscreen form stays in the DOM
 * at `visibility: hidden` with its rect pushed to x=viewport-width — so
 * presence alone is not the panel-state read. Detect the open state by the
 * three ways the host can hide it (visibility / display / pushed-off rect);
 * a host without this panel keeps returning false and the explorer fallback
 * applies.
 */
function filesPanelOpen() {
    const panel = document.querySelector('[data-sidebar-right-panel]');
    if (panel === null)
        return false;
    const cs = getComputedStyle(panel);
    if (cs.visibility === 'hidden' || cs.display === 'none')
        return false;
    return panel.getBoundingClientRect().left < window.innerWidth;
}
/**
 * Map the real DOM ancestor chain (target first, root last) onto the plain
 * SwipeChainNode shape findHorizontalScroller walks. Bounded by the document
 * depth (~15 nodes in this app) and run once per pointerdown, so the
 * getComputedStyle calls are not a per-frame cost.
 */
function chainFrom(target) {
    let node = null;
    let el = target;
    while (el !== null) {
        node = {
            parent: node,
            scrollWidth: el.scrollWidth,
            clientWidth: el.clientWidth,
            overflowX: getComputedStyle(el).overflowX,
        };
        el = el.parentElement;
    }
    return node;
}
/** Whether a modal dialog owns the screen (gestures must yield to it). */
function modalOpen() {
    return document.querySelector('[aria-modal="true"]') !== null;
}
/** True when a full-screen takeover (taskboard / ssh) owns the frame, or any
 *  host conversation.view overlay (trajectory tab, dsh-file-viewer, or a
 *  future third-party view — they all set the generic
 *  `data-conversation-composer-overlay` attribute on their root) is open.
 *  In both cases the drawer edge-swipe gestures yield so horizontal content
 *  scrolling (kanban columns, trajectory tables, CSV/code panes) wins the
 *  left-edge start zone; the FAB still opens the drawer. This reads the
 *  generic overlay attribute directly — deliberately decoupled from the
 *  file-viewer marker, which keys on `.dsfv-panel` only (design
 *  2026-09-06-conversation-overlay-takeover-design.md §4.2). */
function takeoverActive() {
    return (document.documentElement.hasAttribute('data-dsh-taskboard-active') ||
        document.documentElement.hasAttribute('data-dsh-ssh-active') ||
        document.querySelector('[data-conversation-composer-overlay]') !== null);
}
/**
 * Whether a live, non-collapsed text selection owns the pointer stroke.
 * A selection-handle drag (and a long-press selection that appears between
 * pointerdown and the axis lock) is horizontally dominant and geometrically
 * indistinguishable from a drawer swipe — the browser must keep it (#43,
 * iPad WebKit). Feature-detected so the node:test suite can import the
 * predicate without a DOM.
 *
 * TWO selection models must be read, because they are disjoint:
 * - the DOCUMENT selection (window.getSelection) covers message-flow text
 *   and contenteditable hosts;
 * - a selection inside a text control lives on the ELEMENT as
 *   selectionStart/selectionEnd and is INVISIBLE to window.getSelection —
 *   measured on the composer during a hijacked stroke (#44, real iPad):
 *   taStart=0 taEnd=20 while the document selection reported isCollapsed.
 *   Reading only the document selection let the swipe layer arm, lock, and
 *   collapse the composer selection the user was extending.
 * document.activeElement is the right anchor for the element model: a handle
 * drag keeps focus inside the control, and it also covers strokes whose
 * points land outside the control's own box.
 */
function selectionOwnsStroke() {
    if (typeof window === 'undefined')
        return false;
    const sel = window.getSelection();
    if (sel !== null && !sel.isCollapsed)
        return true;
    if (typeof document === 'undefined')
        return false;
    const el = document.activeElement;
    if (el === null)
        return false;
    const tag = el.tagName;
    if (tag !== 'TEXTAREA' && tag !== 'INPUT')
        return false;
    // Input types without a text selection (checkbox, number, email, …) report
    // null here — measured in Chromium — and older WebKit/Gecko throw
    // InvalidStateError instead. Both mean "no text selection is being
    // dragged", never "the control owns this stroke", so neither may be
    // allowed to escape from a pointer handler.
    try {
        const { selectionStart: start, selectionEnd: end } = el;
        return typeof start === 'number' && typeof end === 'number' && start !== end;
    }
    catch {
        return false;
    }
}
/** Whether the swipe layer is on cooldown (animation in flight). */
function onCooldown() {
    return performance.now() < cooldownUntil;
}
/**
 * Draggable-element yield mark (2026-09-11, 桌宠拖动冲突 D 方案的 C 侧):
 * a dragging component (desktop pet, floating ball, drag-to-reorder, …)
 * marks itself with `data-mobile-nav-dragging` while its drag is live — on
 * the element the pointer is holding (or any ancestor), or on
 * documentElement/body as a global mark when the dragged node moves around
 * or the dragger prefers not to touch the node tree. The gesture layer
 * reads the mark at pointerdown AND at every axis-lock attempt before the
 * stroke locks: a mark present at either point yields the whole stroke (no
 * drawer arm, no touchmove preventDefault) because the two layers would
 * otherwise both answer the same pointer stream — the exact bug the probe
 * reproduces (draggable-conflict-probe pet.t1: a 56px floating ball dragged
 * rightward inside the fifth-pass 45% zone opened the drawer mid-drag).
 * Semantics mirror selectionOwnsStroke: the mark must be up by the first
 * few move events (a pointerdown handler is the natural place); once the
 * stroke axis-locks the gesture stays committed — a mark appearing
 * mid-locked-stroke does not unwind an already-armed open follow.
 */
function dragMarkYields(event) {
    if (document.documentElement.hasAttribute('data-mobile-nav-dragging'))
        return true;
    if (document.body.hasAttribute('data-mobile-nav-dragging'))
        return true;
    return (event.target instanceof Element &&
        event.target.closest('[data-mobile-nav-dragging]') !== null);
}
/** Upper bound (px) of the "small floating widget" positional heuristic.
 * The real-world reference is dsh-pet's floating ball (kz2Bea_float,
 * position:fixed, measured 148x160 on the live profile page) — 160 would
 * sit exactly on that widget's edge; 200 leaves headroom for sibling
 * plugin widgets while a full-screen overlay (backdrop, sheets, dialogs)
 * still cannot pass. */
const FLOATING_WIDGET_MAX_PX = 200;
/**
 * Floating-widget positional yield (2026-09-11, 悬浮窗拖动冲突 B 侧): plugins
 * ship draggable floating widgets (desktop-pet / floating-ball / draggable
 * panel shapes) that carry NO standard "draggable" DOM mark, yet the user
 * presses the widget itself — so the stroke's start target sits inside that
 * widget's layer. Draggable widgets almost always live in a SMALL
 * freely-positioned layer (position: fixed | absolute, own box ≤ 160px)
 * hovering above the page, so walk the ancestor chain from the event target:
 * the first small positioned ancestor counts as a floating widget and the
 * stroke yields (no arm, no touchmove preventDefault). Pairs with
 * dragMarkYields (cooperation mark) which needs no shape guessing.
 * Excluded: anything inside our own frame subtree — the FAB / backdrop /
 * drawer content carry their own gesture semantics and must never be
 * misread as floating widgets (the closed-state FAB sits in the start zone).
 * ponytail: no DOM-standard draggable signal exists; shape ≈ draggable is an
 * approximation with a known ceiling — a STATIC small positioned element
 * (e.g. a message badge) also yields, costing a stroke start under a
 * ≤160px dot; a REAL widget that misses (bigger layer, static positioning)
 * upgrades via the data-mobile-nav-dragging mark or by raising the cap.
 */
function findFloatingWidget(target) {
    if (target.closest('[data-mobile-nav="frame"]') !== null)
        return null;
    let el = target;
    while (el !== null) {
        if (el instanceof HTMLElement) {
            const cs = getComputedStyle(el);
            if ((cs.position === 'fixed' || cs.position === 'absolute') &&
                el.offsetWidth <= FLOATING_WIDGET_MAX_PX &&
                el.offsetHeight <= FLOATING_WIDGET_MAX_PX) {
                return el;
            }
        }
        el = el.parentElement;
    }
    return null;
}
function floatingWidgetYields(event) {
    return (event.target instanceof Element &&
        findFloatingWidget(event.target) !== null);
}
/**
 * Cache the follow geometry for a freshly locked stroke. Runs ONCE per
 * stroke (one getComputedStyle, plus one getBoundingClientRect only for the
 * cold-start fallback); the per-move path afterwards is write-only.
 *
 * CLOSE strokes follow from a px baseline read here. OPEN strokes cannot:
 * the host renders TWO different subtrees in the same sidebar column —
 * collapsed it is a ~206px rail holding only Task Board / SSH / Files /
 * Session log (79 nodes, ZERO `role=treeitem`), open it is the ~280px drawer
 * with the session tree and footer (389 nodes, 15 treeitems). Dragging the
 * closed column would only reveal the rail (measured 2026-08-29, the user's
 * "完全不同的 UI、没有真实会话、位置全乱" report). The open direction therefore
 * commits FIRST and follows AFTER (armOpenFollow), which is also why its
 * baseline must stay a percentage rather than a px value cached here.
 */
function closeDrawerAnimated(ctx) {
    if (!drawerOpen())
        return false;
    ctx.layout.toggleSidebar();
    return true;
}
function abortStroke(_ctx, _immediate = false) {
    reset();
}
/** Start a stroke; returns true when it may be tracked. */
function beginStroke(event, rtl, viewportWidthPx) {
    if (onCooldown())
        return false;
    if (modalOpen())
        return false;
    if (takeoverActive())
        return false;
    // A live text selection owns the stroke (a selection-handle drag is
    // horizontally dominant and geometrically identical to a swipe — #43,
    // iPad WebKit): yield before any geometric test. This also blocks
    // swipe-open while a stale selection is alive; one tap collapses the
    // selection everywhere, and backdrop tap-to-close is unaffected (a tap
    // never reaches tryLock).
    if (selectionOwnsStroke())
        return false;
    // A live draggable (data-mobile-nav-dragging, see dragMarkYields) owns the
    // stroke: yield before any geometric test so the drawer cannot arm for a
    // drag that starts inside the start zone.
    if (dragMarkYields(event))
        return false;
    // Plugin-shipped draggable floating widgets (pet / floating-ball shapes
    // without any cooperation mark) yield the same way, via the positional
    // heuristic — the user pressed the widget itself.
    if (floatingWidgetYields(event))
        return false;
    if (!(event.target instanceof Element))
        return false;
    // A stroke beginning inside a genuinely horizontally scrollable container
    // belongs to that scroller (the stats line, a message code block, any
    // carousel): yield it so its native horizontal pan survives — and so the
    // wide 45%-of-viewport start zone cannot turn a strip scroll into a
    // drawer open (failure scenario C1). Applies to both branches: inside the
    // drawer the same "scroller owns horizontal" semantics should hold.
    if (findHorizontalScroller(chainFrom(event.target)) !== null)
        return false;
    const open = drawerOpen();
    const filesZonePx = startZonePxFor(viewportWidthPx, FILES_ZONE_RATIO);
    if (open) {
        // Close strokes may start ANYWHERE over the frame (2026-08-29 sixth
        // round, user report 「希望打开抽屉之后以外的部分可以进行左滑」). The
        // previous gate required the start point inside the drawer's own
        // geometry and explicitly rejected the backdrop, so the ~28% of the
        // screen beside the drawer swallowed every swipe — combined with the
        // leftward verdict being refused, closing felt impossible. Nothing else
        // owns a horizontal stroke while the drawer is open (the conversation is
        // behind the backdrop), so the whole frame is fair game.
        //
        // 2026-09-13 narrowing (user decision): the RIGHT zone beside the drawer
        // now belongs to the files gesture. Its leftward stroke must NOT close
        // the drawer (the files panel would mount UNDER the drawer — z-1100 —
        // and be invisible); its rightward stroke keeps the animated close via
        // classifyFilesSwipe's 'close' verdict. The left zone / drawer content
        // keeps every pre-existing drawer behavior. Drawer-mode follow painting
        // only ever maps LEFTWARD (followTranslate's close branch), which is
        // exactly the direction the narrowing removes from this zone — no close
        // follow is lost by the routing (probe swipe.close-follow-reaches-slot
        // was relocated into the drawer family accordingly).
        //
        // Tap-to-close on the backdrop is unaffected: a tap never reaches
        // tryLock, so endStroke returns on !wasTracking without writing a
        // consume mark, and the document-capture click handler passes backdrop /
        // FAB clicks through unconditionally anyway.
        const frame = (0, phone_chrome_ts_1.getFrame)();
        if (frame === null)
            return false;
        const rect = frame.getBoundingClientRect();
        if (event.clientX < rect.left || event.clientX > rect.right)
            return false;
        if (event.clientY < rect.top || event.clientY > rect.bottom)
            return false;
        // A session-row action menu (kebab) owns its own tap.
        if (event.target.closest('[class*="sessionRow"] button') !== null)
            return false;
        //
        // 2026-09-17 (owner: the judgment zone must end at the drawer's right
        // edge): inside the drawer BODY the drawer family always wins. The files
        // zone is viewport-relative (0.45 from the right edge = x >= 214 at 390px)
        // and overlaps the 280px drawer by 66px, so that sliver of the drawer's own
        // surface used to answer 'none' to a leftward drag - touching the drawer and
        // dragging left did nothing. Routing on the drawer's live rect (not a
        // hardcoded width) keeps the rule true at every viewport: at >= 509px the
        // 0.45 zone starts right of the drawer and nothing changes. Outside the
        // body the files routing, including its leftward no-op, is untouched.
        const drawer = findDrawer();
        const drawerRect = drawer === null ? null : drawer.getBoundingClientRect();
        const insideDrawer = drawerRect !== null && event.clientX >= drawerRect.left && event.clientX <= drawerRect.right;
        strokeMode = openStateStartMode(insideDrawer, filesZoneHit(event.clientX, viewportWidthPx, rtl, filesZonePx));
    }
    else if (hitTestStart(event.clientX, viewportWidthPx, rtl, { startZonePx: startZonePxFor(viewportWidthPx) })) {
        strokeMode = 'drawer';
    }
    else if (filesZoneHit(event.clientX, viewportWidthPx, rtl, filesZonePx)) {
        strokeMode = 'files';
    }
    else {
        return false;
    }
    trackingPointer = event.pointerId;
    tracking = false;
    startX = event.clientX;
    startY = event.clientY;
    samples = [{ t: event.timeStamp, x: event.clientX }];
    return true;
}
/**
 * Axis-lock the stroke once its dominant axis has moved LOCK_PX. Horizontal
 * dominance (|dx| > |dy|) locks to X and is tracked; vertical dominance
 * abandons the stroke back to native scrolling (browser takes over, no
 * further preventDefault). Once locked the axis never re-decides — matching
 * MUI's UNCERTAINTY_THRESHOLD semantics.
 */
function tryLock(event) {
    const dx = event.clientX - startX;
    const dy = event.clientY - startY;
    if (Math.max(Math.abs(dx), Math.abs(dy)) < LOCK_PX)
        return false;
    // Second timing window for the drag mark (same pattern as the selection
    // check in onPointerMove): the dragger often raises the mark in its own
    // pointerdown/move handler, i.e. AFTER our beginStroke ran. Re-check at
    // every lock attempt so the stroke yields before the axis locks.
    if (dragMarkYields(event) || floatingWidgetYields(event)) {
        reset();
        return false;
    }
    if (Math.abs(dx) <= Math.abs(dy)) {
        // Vertical-dominant: hand the touch back to scrolling.
        reset();
        return false;
    }
    tracking = true;
    lockDrawerOpen = drawerOpen();
    if (strokeMode === 'files') {
        lockFilesOpen = filesPanelOpen();
        (0, gesture_guard_ts_1.markStrokeLocked)();
        return true;
    }
    (0, gesture_guard_ts_1.markStrokeLocked)();
    return true;
}
/** Append a sample and prune the window. */
function pushSample(event) {
    samples.push({ t: event.timeStamp, x: event.clientX });
    const cutoff = event.timeStamp - VELOCITY_WINDOW_MS;
    let i = 0;
    while (i < samples.length - 1 && samples[i].t < cutoff)
        i += 1;
    if (i > 0)
        samples = samples.slice(i);
}
/**
 * Release the stroke: classify, then either commit or spring back.
 *
 * B 档 ordering is load-bearing: the verdict is computed FIRST (the follow
 * position IS dx, so classifySwipe decides complete-vs-revert exactly as in
 * A 档), then the inline follow styles are dropped — restoring the host
 * transition and clearing the transform starts an animation toward the
 * drawer's CURRENT host state — and only then does the commit flip the host
 * state, retargeting that transition within the SAME task. No paint happens
 * between the two, so the user sees one continuous motion from the finger
 * position into the final state; a reverted stroke simply animates home.
 *
 * An ARMED OPEN follow inverts the commit: the host state was already
 * flipped at arm time, so a positive verdict must NOT toggle again (that
 * would close the drawer the user just pulled out) and a negative verdict
 * must toggle BACK. Either way the inline release comes first, so the host
 * transition animates from the finger position to whichever state wins.
 */
function endStroke(ctx, event, rtl, viewportWidthPx) {
    const wasTracking = tracking;
    const filesMode = strokeMode === 'files';
    const filesOpenAtLock = lockFilesOpen;
    const vel = slidingVelocity(samples, VELOCITY_WINDOW_MS, event.timeStamp);
    const dx = event.clientX - startX;
    const dy = event.clientY - startY;
    reset();
    if (!wasTracking)
        return;
    const modal = modalOpen();
    // An armed open follow has already flipped the marker, so classifySwipe
    // must still be asked the question the USER answered: it was a closed
    // drawer when the stroke began (lockDrawerOpen), which is what the stored
    // flag holds — never re-read drawerOpen() here.
    const verdict = modal || onCooldown()
        ? 'none'
        : filesMode
            ? classifyFilesSwipe({
                distanceRatio: FILES_DISTANCE_RATIO,
                velocity: FILES_VELOCITY,
                lockPx: LOCK_PX,
                viewportWidthPx,
                panelOpen: filesOpenAtLock,
                drawerOpen: lockDrawerOpen,
                drawerCloseDistanceRatio: CLOSE_DISTANCE_RATIO,
            }, { dx, dy, velX: vel }, rtl)
            : classifySwipe({
                openDistanceRatio: OPEN_DISTANCE_RATIO,
                closeDistanceRatio: CLOSE_DISTANCE_RATIO,
                velocityWindowMs: VELOCITY_WINDOW_MS,
                openVelocity: OPEN_VELOCITY,
                closeVelocity: CLOSE_VELOCITY,
                lockPx: LOCK_PX,
                cooldownMs: COOLDOWN_MS,
                startZonePx: startZonePxFor(viewportWidthPx),
                viewportWidthPx,
                drawerOpen: lockDrawerOpen,
            }, { dx, dy, velX: vel }, rtl);
    // Terminal styles, per verdict. CLOSE commits are LATE: animate the inline
    // transform into the closed slot and flip the host only when the drawer is
    // already off-screen (commitFollowClose → commitWithAnimation) — flipping
    // first swaps the sidebar subtree mid-animation (measured: width 280→206
    // at t≈200ms of the 280ms transition, tx jumped backward). OPEN verdicts
    // and the revert/modal/cooldown paths keep the plain release: the host
    // stays in its current state, so its own transition finishes the motion
    // and no subtree swap can be in flight. Every path either releases or
    // hands the inline pair to the pending commit — it can never leak.
    if (event.target instanceof Element) {
        if (verdict === 'close') {
            markStrokeConsumed(event.target);
            if (drawerOpen())
                ctx.layout.toggleSidebar();
            cooldownUntil = performance.now() + COOLDOWN_MS;
            return;
        }
        if (verdict === 'open') {
            markStrokeConsumed(event.target);
            if (!drawerOpen())
                ctx.layout.toggleSidebar();
            cooldownUntil = performance.now() + COOLDOWN_MS;
            return;
        }
        if (verdict === 'files') {
            filesToggleFn();
            markStrokeConsumed(event.target);
            cooldownUntil = performance.now() + COOLDOWN_MS;
            return;
        }
        if (modal || (filesMode && verdict === 'none')) {
            markStrokeConsumed(event.target);
        }
    }
}
/**
 * Mark the released stroke so its synthetic click cannot re-toggle the drawer
 * or activate a row.
 *
 * The mark walks the ancestor chain up to the DRAWER when the stroke started
 * inside it: the backdrop is a frame child, so stopping at the frame would
 * make the host treat a genuine backdrop tap within the window as consumed
 * and swallow the close (the "tap twice to close" bug). A stroke that started
 * OUTSIDE the drawer (the left-edge start zone, or — since closing accepts
 * the whole frame — the backdrop itself) has no drawer in its chain, so the
 * walk would otherwise run all the way to the document root and briefly
 * shadow every tap on the page; the frame is the tightest correct stop for
 * those, and it is what must be marked anyway, because a backdrop-started
 * close stroke needs its own overlay click consumed.
 */
function markStrokeConsumed(target) {
    const drawer = findDrawer();
    const upTo = drawer !== null && drawer.contains(target) ? drawer : (0, phone_chrome_ts_1.getFrame)() ?? null;
    (0, gesture_guard_ts_1.markGestureConsumed)(target, CONSUME_WINDOW_MS, upTo);
    consumedEl = target;
}
/** Forget stroke state (called on cancel / visibility change / blur). */
function reset() {
    trackingPointer = 0;
    tracking = false;
    samples = [];
    strokeMode = 'drawer';
    lockFilesOpen = false;
    (0, gesture_guard_ts_1.clearStrokeLocked)();
}
/** The logical reading direction of the frame (RTL support). */
function frameRtl() {
    const frame = (0, phone_chrome_ts_1.getFrame)();
    return frame !== null && getComputedStyle(frame).direction === 'rtl';
}
/** Install the gesture layer for the current mobile breakpoint. */
function installSidebarSwipe(ctx, filesToggle) {
    (0, phone_chrome_ts_1.installMobileEffect)(ctx, 'dsh-web-mobile: sidebar swipe gestures', () => {
        filesToggleFn = filesToggle;
        const viewportWidth = () => window.innerWidth || document.documentElement.clientWidth || 0;
        const onPointerDown = (event) => {
            // A new pointer starts a new interaction epoch: drop the previous
            // stroke's click gate. When the browser never delivers the synthetic
            // click (iOS shells suppress it after a swipe), this — together with
            // the short CONSUME_WINDOW_MS — keeps the next genuine tap alive
            // instead of eating it at the document-capture click handler.
            consumedEl = null;
            (0, gesture_guard_ts_1.clearStrokeLocked)(); // belt-and-suspenders: a lost stroke must not leak its lock into this epoch
            if (event.pointerType !== 'touch' && event.pointerType !== 'pen')
                return;
            // A second finger means the browser owns this interaction (pinch zoom),
            // and a two-finger drag is never a drawer swipe. Merely ignoring the
            // extra pointer would keep the stroke alive — and with it the
            // touchmove preventDefault below, which cancels the native pinch. On
            // iOS that pinch is the only way back out of a zoom, so fighting it
            // recreates exactly the trap #45 reported. Hand the whole interaction
            // back instead.
            if (trackingPointer !== 0 && trackingPointer !== event.pointerId) {
                abortStroke(ctx);
                return;
            }
            beginStroke(event, frameRtl(), viewportWidth());
        };
        const onPointerMove = (event) => {
            if (event.pointerId !== trackingPointer)
                return;
            // A modal may rise mid-stroke (e.g. an a11y trap opening) — spec review
            // 缺陷 1's guard, now per-MOVE because B 档 paints a transform the
            // modal must not inherit: abandon and spring the drawer back.
            if (modalOpen() || takeoverActive()) {
                abortStroke(ctx);
                return;
            }
            if (!tracking) {
                if (selectionOwnsStroke()) {
                    reset();
                    return;
                }
                if (tryLock(event)) {
                    pushSample(event);
                }
            }
            else {
                pushSample(event);
            }
        };
        const onPointerUp = (event) => {
            if (event.pointerId !== trackingPointer)
                return;
            endStroke(ctx, event, frameRtl(), viewportWidth());
        };
        const onPointerCancel = (event) => {
            if (event.pointerId !== trackingPointer)
                return;
            abortStroke(ctx);
        };
        // The browser may synthesize a click a few ms after the stroke's
        // pointerup. The host overlay handlers and the FAB / backdrop element
        // listeners would treat it as a tap; swallow it at document capture so
        // a swipe can never toggle twice or navigate a row. Non-gesture taps
        // (no live mark) pass through untouched.
        //
        // A click whose target is (or is inside) the backdrop or the FAB is
        // NEVER a gesture's synthetic click: the stroke start is always the
        // left-edge start zone or the drawer content, never the backdrop (outside
        // the drawer, on the right) or the FAB. The mark chain can reach them
        // in degenerate hit-test cases (e.g. a stroke starting on a point where
        // the empty drawer does not register as the event target), and
        // swallowing that click would break the "tap the backdrop to close"
        // path — the "tap twice to close" bug. Let those clicks through.
        const onClick = (event) => {
            if (consumedEl === null)
                return;
            if (!(event.target instanceof Element))
                return;
            // A genuine backdrop / FAB tap is always let through: their own click
            // listeners toggle the drawer, and a consume mark that walked to the
            // document root would otherwise swallow it ("tap twice to close").
            // The one exception is a click on the overlay element that STARTED the
            // just-committed stroke — since close strokes may begin anywhere over
            // the frame, the backdrop can now be the stroke's own start target,
            // and letting its synthetic click through would re-toggle the drawer
            // straight back open.
            const overlay = event.target.closest('[data-sidebar-mask], [class*="drawerMask"], [data-mobile-nav="fab"]');
            if (overlay !== null && !overlay.contains(consumedEl))
                return;
            if (!(0, gesture_guard_ts_1.consumeIfGestured)(event))
                return;
            event.stopPropagation();
            event.preventDefault();
            consumedEl = null;
        };
        const onVisibility = () => {
            if (document.hidden)
                abortStroke(ctx);
        };
        // Edge-touch priority (iOS UIScreenEdgePanGestureRecognizer semantics):
        // a stroke that began inside the left-edge start zone must never be
        // claimed by native scrolling. touch-action: pan-y already forbids the
        // browser from panning it horizontally; this preventDefault (passive:
        // false) additionally stops the vertical-scroll claim, so the pointer
        // event stream reaches the gesture layer intact on browsers where the
        // scroller wins the race (iOS Safari in particular — headless cannot
        // reproduce that behavior). Vertical-dominant strokes abandon the
        // gesture (reset() clears trackingPointer), so scrolling resumes for
        // touches that were never swipes. Strokes starting inside a genuinely
        // horizontally scrollable container never reach this state at all
        // (beginStroke rejects them via findHorizontalScroller), so their
        // native horizontal pan is never prevented.
        //
        // Multi-touch is the one case that must never be prevented: two fingers
        // on the screen mean a pinch, and preventDefault on those touchmoves
        // cancels the browser's zoom gesture. The pointerdown guard above
        // already abandons the stroke when a second finger lands; this is the
        // belt-and-braces path for engines that hand the gesture to the
        // compositor without delivering a second pointerdown (#46 real-device
        // report: pinch-out zoomed but pinch-in would not zoom back).
        const onTouchMove = (event) => {
            if (trackingPointer === 0)
                return;
            if (event.touches.length > 1) {
                abortStroke(ctx);
                return;
            }
            event.preventDefault();
        };
        document.addEventListener('pointerdown', onPointerDown, true);
        document.addEventListener('pointermove', onPointerMove, true);
        document.addEventListener('pointerup', onPointerUp, true);
        document.addEventListener('pointercancel', onPointerCancel, true);
        document.addEventListener('click', onClick, true);
        document.addEventListener('touchmove', onTouchMove, { capture: true, passive: false });
        const onBlur = () => abortStroke(ctx);
        document.addEventListener('visibilitychange', onVisibility);
        window.addEventListener('blur', onBlur);
        return () => {
            document.removeEventListener('pointerdown', onPointerDown, true);
            document.removeEventListener('pointermove', onPointerMove, true);
            document.removeEventListener('pointerup', onPointerUp, true);
            document.removeEventListener('pointercancel', onPointerCancel, true);
            document.removeEventListener('click', onClick, true);
            document.removeEventListener('touchmove', onTouchMove, { capture: true });
            document.removeEventListener('visibilitychange', onVisibility);
            window.removeEventListener('blur', onBlur);
            abortStroke(ctx, true);
        };
    });
}

};
__modules["effects/file-upload.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.installFileUpload = installFileUpload;
/**
 * 原生文件上传触发器：使用 MutationObserver 锚定 composer 卡片，
 * 注入触发宿主 hidden input 的原生按钮。
 */
function installFileUpload(ctx) {
    ctx.effect(() => {
        const PAPERCLIP_SVG = `<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><g transform="rotate(-45 12 12)"><path d="M21.44 11.05l-9.19 9.19a6 6 0 0 1-8.49-8.49l9.19-9.19a4 4 0 0 1 5.66 5.66l-9.2 9.19a2 2 0 0 1-2.83-2.83l8.49-8.48"/></g></svg>`;
        const observer = new MutationObserver(() => {
            const card = document.querySelector('[data-composer-card]');
            if (!card || card.querySelector('[data-mobile-nav="file-upload"]'))
                return;
            const hostInput = card.querySelector('input[type=file]');
            if (!hostInput)
                return;
            const btn = document.createElement('button');
            btn.type = 'button';
            btn.dataset.mobileNav = 'file-upload';
            btn.innerHTML = PAPERCLIP_SVG;
            btn.ariaLabel = '上传文件';
            btn.title = '上传文件';
            btn.onclick = (e) => {
                e.preventDefault();
                e.stopPropagation();
                hostInput.click();
            };
            // 寻找工具栏容器
            const tools = card.querySelector('[class*="_tools"]') || card.querySelector('[class*="_modes"]');
            if (tools) {
                tools.appendChild(btn);
            }
        });
        observer.observe(document.body, { childList: true, subtree: true });
        return () => observer.disconnect();
    }, 'dsh-mobile-lite: file-upload injector');
}

};
__modules["effects/focus-protection.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.requestFocusProtection = requestFocusProtection;
// Read-only on mount; the POST exists only in the user's switch handler.
async function requestFocusProtection(enabled, signal) {
    const action = enabled !== undefined;
    const endpoint = new URL(`plugins/dsh-mobile-lite/command-menu-focus${action ? '' : '-status'}`, document.baseURI);
    const response = await fetch(endpoint, {
        method: action ? 'POST' : 'GET', cache: 'no-store', credentials: 'same-origin', signal,
        ...(action ? {
            headers: { 'content-type': 'application/json', 'x-dsh-mobile-lite-action': 'focus-protection' },
            body: JSON.stringify({ enabled }),
        } : {}),
    });
    const value = await response.json();
    if (!['active', 'disabled', 'failed'].includes(value.state)
        || !(typeof value.enabled === 'boolean' || value.enabled === null)
        || typeof value.message !== 'string'
        || (value.state === 'active' && value.enabled !== true)
        || (value.state === 'disabled' && value.enabled !== false)) {
        throw new Error(typeof value.message === 'string' ? value.message : '宿主返回了无效状态。');
    }
    return { ...value, error: !response.ok };
}

};
__modules["effects/text-width.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.installTextWidth = installTextWidth;
const react_1 = require("react");
const phone_chrome_ts_1 = require("./effects/phone-chrome.js");
const focus_protection_ts_1 = require("./effects/focus-protection.js");
const SETTINGS_LABEL = `Mobile Lite v${__DSH_MOBILE_LITE_VERSION__}`;
const STORAGE_KEY = 'dsh-mobile-lite.text-width';
const FLOW = '[data-chat-flow]:not([data-chat-flow] [data-chat-flow])';
const CHAT = '[data-slot="main"] [data-conversation-content][data-conversation-region="chat"] [data-conversation-scroll]';
const COLUMN = `${CHAT} ${FLOW}`;
const SCROLLER = `${CHAT} :has(> ${FLOW})`;
const EDGE = 8;
function readPreference() {
    try {
        const value = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? 'null');
        if (value !== null && Number.isInteger(value.width) && value.width > 0 && value.width <= 2400) {
            return { enabled: value.enabled === true, width: value.width };
        }
    }
    catch { /* Unavailable or invalid browser storage uses the disabled default. */ }
    return { enabled: false, width: 680 };
}
function installTextWidth(ctx) {
    let preference = readPreference();
    let style;
    const sync = () => {
        style?.remove();
        style = undefined;
        if (!preference.enabled)
            return;
        style = document.createElement('style');
        style.dataset.pluginCss = 'dsh-mobile-lite-text-width';
        // After reducing the scroller gutter to 8px, subtract the released space
        // to retain the native column as a responsive lower bound. The shared
        // Host width variable and the composer remain untouched.
        style.textContent = `@media ${phone_chrome_ts_1.MOBILE_QUERY} {
      ${SCROLLER} { padding-inline: ${EDGE}px !important; }
      ${COLUMN} {
        max-width: min(100%, max(
          min(var(--dsh-chat-content-width), calc(100% - 2 * (var(--dsh-composer-side-clearance) + 16px - ${EDGE}px))),
          ${preference.width}px
        )) !important;
      }
    }`;
        document.head.appendChild(style);
    };
    const limits = () => {
        if (!window.matchMedia(phone_chrome_ts_1.MOBILE_QUERY).matches)
            return undefined;
        // Measure the native layout with only our own stylesheet disabled.
        if (style !== undefined)
            style.disabled = true;
        try {
            const column = document.querySelector(COLUMN);
            const scroller = column?.parentElement;
            if (column === null || column === undefined || scroller === null || scroller === undefined)
                return undefined;
            const measured = column.getBoundingClientRect().width;
            if (measured <= 0)
                return undefined;
            const min = Math.ceil(measured);
            return { min, max: Math.max(min, Math.floor(scroller.clientWidth - EDGE * 2)) };
        }
        finally {
            if (style !== undefined)
                style.disabled = false;
        }
    };
    const save = (next) => {
        preference = next;
        sync();
        try {
            localStorage.setItem(STORAGE_KEY, JSON.stringify(next));
            return true;
        }
        catch {
            return false;
        }
    };
    ctx.effect(() => {
        sync();
        return () => { style?.remove(); style = undefined; };
    }, 'dsh-mobile-lite: optional text width stylesheet');
    function FocusProtectionSettings() {
        const [protection, setProtection] = (0, react_1.useState)({
            state: 'checking', enabled: null, message: '正在读取输入法保护状态。',
        });
        const [busy, setBusy] = (0, react_1.useState)(false);
        const pending = (0, react_1.useRef)(false);
        const mounted = (0, react_1.useRef)(false);
        const initialRequest = (0, react_1.useRef)(undefined);
        const refresh = async (enabled) => {
            if (pending.current)
                return;
            initialRequest.current?.abort();
            pending.current = true;
            setBusy(true);
            try {
                const result = await (0, focus_protection_ts_1.requestFocusProtection)(enabled);
                if (mounted.current)
                    setProtection(result);
            }
            catch (error) {
                if (mounted.current)
                    setProtection({
                        state: 'unknown', enabled: null,
                        message: `${error instanceof Error ? error.message : '无法读取宿主状态。'} 请刷新状态确认后再操作。`,
                    });
            }
            finally {
                pending.current = false;
                if (mounted.current)
                    setBusy(false);
            }
        };
        (0, react_1.useEffect)(() => {
            mounted.current = true;
            const controller = new AbortController();
            initialRequest.current = controller;
            (0, focus_protection_ts_1.requestFocusProtection)(undefined, controller.signal)
                .then(result => { if (mounted.current && !controller.signal.aborted)
                setProtection(result); })
                .catch(() => {
                if (mounted.current && !controller.signal.aborted)
                    setProtection({
                        state: 'unknown', enabled: null, message: '无法读取宿主状态，请刷新状态重试。',
                    });
            });
            return () => { mounted.current = false; controller.abort(); };
        }, []);
        return (0, react_1.createElement)('section', { style: { display: 'flex', flexDirection: 'column', gap: '12px' } }, (0, react_1.createElement)('h2', { style: { margin: 0, fontSize: '18px' } }, '历史会话与菜单输入法保护'), (0, react_1.createElement)('p', { style: { margin: 0, color: 'var(--dsw-alias-label-secondary)', lineHeight: 1.6 } }, '宿主适配已验证：DSH 0.2.3-alpha.4（结构与接口检查）；Android 输入法实机效果待验证。其他宿主版本会在注入前校验结构。'), (0, react_1.createElement)('p', { style: { margin: 0, color: 'var(--dsw-alias-label-secondary)', lineHeight: 1.6 } }, '避免打开历史会话或“+”菜单时自动弹出输入法，点击输入框仍可正常输入。打开时备份并注入，关闭时安全恢复。操作后请刷新页面；此设置作用于当前 DSH 安装。'), (0, react_1.createElement)('label', { style: { display: 'flex', alignItems: 'center', gap: '8px', minHeight: '40px' } }, (0, react_1.createElement)('input', {
            type: 'checkbox', role: 'switch', checked: protection.enabled === true,
            'aria-checked': protection.enabled === true, 'aria-describedby': 'dsh-mobile-lite-focus-status',
            disabled: busy || protection.enabled === null,
            onChange: (event) => { void refresh(event.currentTarget.checked); },
        }), '启用输入法保护'), (0, react_1.createElement)('p', {
            id: 'dsh-mobile-lite-focus-status', role: protection.error || protection.state === 'failed' || protection.state === 'unknown' ? 'alert' : 'status',
            style: { margin: 0, color: 'var(--dsw-alias-label-secondary)', lineHeight: 1.6 },
        }, busy ? '正在处理，请稍候…' : protection.message), typeof protection.retryEnabled === 'boolean' ? (0, react_1.createElement)('button', {
            type: 'button', disabled: busy, onClick: () => { void refresh(protection.retryEnabled); },
            style: {
                alignSelf: 'flex-start', font: 'inherit', color: 'var(--dsw-alias-label-primary)',
                background: 'var(--dsw-alias-bg-layer-2)', border: '1px solid var(--dsw-alias-border-l2)',
                borderRadius: '8px', padding: '8px 12px', minHeight: '40px',
            },
        }, '重试生效') : null, (0, react_1.createElement)('button', {
            type: 'button', disabled: busy, onClick: () => { void refresh(); },
            style: {
                alignSelf: 'flex-start', font: 'inherit', color: 'var(--dsw-alias-label-primary)',
                background: 'var(--dsw-alias-bg-layer-2)', border: '1px solid var(--dsw-alias-border-l2)',
                borderRadius: '8px', padding: '8px 12px', minHeight: '40px',
            },
        }, '刷新状态'));
    }
    function TextWidthSettings() {
        const [enabled, setEnabled] = (0, react_1.useState)(preference.enabled);
        const [draft, setDraft] = (0, react_1.useState)(String(preference.width));
        const [range, setRange] = (0, react_1.useState)(undefined);
        const [feedback, setFeedback] = (0, react_1.useState)('');
        const [error, setError] = (0, react_1.useState)(false);
        (0, react_1.useEffect)(() => {
            const initialRange = limits();
            setRange(initialRange);
            if (initialRange)
                setDraft(String(Math.max(initialRange.min, Math.min(initialRange.max, preference.width))));
            const refresh = () => { setRange(limits()); };
            window.addEventListener('resize', refresh);
            return () => { window.removeEventListener('resize', refresh); };
        }, []);
        const apply = () => {
            const latest = limits();
            setRange(latest);
            const width = Number(draft);
            if (!latest || !Number.isInteger(width) || width < latest.min || width > latest.max) {
                setError(true);
                setFeedback(latest ? `请输入 ${latest.min}–${latest.max} 之间的整数。` : '请在移动端打开一个对话后设置。');
                return;
            }
            const persisted = save({ enabled: true, width });
            setError(false);
            setFeedback(persisted ? `已应用：${width}px` : `已应用：${width}px；浏览器无法保存，刷新后会恢复默认。`);
        };
        const controlStyle = {
            font: 'inherit', color: 'var(--dsw-alias-label-primary)',
            background: 'var(--dsw-alias-bg-layer-2)', border: '1px solid var(--dsw-alias-border-l2)',
            borderRadius: '8px', padding: '8px 12px', minHeight: '40px',
        };
        return (0, react_1.createElement)('section', {
            style: { display: 'flex', flexDirection: 'column', gap: '16px', maxWidth: '680px', paddingBottom: '24px' },
        }, (0, react_1.createElement)('p', { style: { margin: 0, color: 'var(--dsw-alias-label-secondary)' } }, `当前插件：${SETTINGS_LABEL}`), (0, react_1.createElement)(FocusProtectionSettings), (0, react_1.createElement)('h2', { style: { margin: 0, fontSize: '18px' } }, '移动端正文宽度'), (0, react_1.createElement)('p', { style: { margin: 0, color: 'var(--dsw-alias-label-secondary)', lineHeight: 1.6 } }, '默认关闭。打开开关、输入宽度，点击“应用”后生效；关闭开关立即恢复 DSH 布局。设置仅保存在当前浏览器。'), (0, react_1.createElement)('label', { style: { display: 'flex', alignItems: 'center', gap: '8px', minHeight: '40px' } }, (0, react_1.createElement)('input', {
            type: 'checkbox', role: 'switch', checked: enabled, 'aria-checked': enabled,
            onChange: (event) => {
                const next = event.currentTarget.checked;
                setEnabled(next);
                setError(false);
                if (!next) {
                    const persisted = save({ ...preference, enabled: false });
                    setFeedback(persisted ? '已关闭，宽度样式已移除。' : '已关闭；浏览器无法保存，刷新后可能恢复之前的设置。');
                }
                else
                    setFeedback('待应用：确认宽度后点击“应用”。');
            },
        }), '启用正文宽度控制'), (0, react_1.createElement)('label', { style: { display: 'flex', flexDirection: 'column', gap: '8px' } }, '正文宽度（px）', (0, react_1.createElement)('input', {
            type: 'number', step: 1, min: range?.min, max: range?.max, value: draft,
            disabled: !enabled || !range, 'aria-invalid': error,
            'aria-describedby': 'dsh-mobile-lite-width-range dsh-mobile-lite-width-feedback',
            style: { ...controlStyle, width: '160px', boxSizing: 'border-box' },
            onChange: (event) => {
                setDraft(event.currentTarget.value);
                setError(false);
                setFeedback('待应用');
            },
        })), (0, react_1.createElement)('p', { id: 'dsh-mobile-lite-width-range', style: { margin: 0, color: 'var(--dsw-alias-label-secondary)' } }, range ? `DSH 当前默认：${range.min}px；可用范围：${range.min}–${range.max}px。` : '请在移动端打开一个对话后设置。'), (0, react_1.createElement)('button', {
            type: 'button', disabled: !enabled || !range, onClick: apply,
            style: { ...controlStyle, alignSelf: 'flex-start', opacity: !enabled || !range ? 0.5 : 1 },
        }, '应用'), (0, react_1.createElement)('p', {
            id: 'dsh-mobile-lite-width-feedback', role: error ? 'alert' : 'status',
            style: { margin: 0, color: error ? 'var(--dsw-alias-state-error-primary)' : 'var(--dsw-alias-label-secondary)' },
        }, feedback));
    }
    const slots = ctx.get('slots');
    if (slots !== undefined)
        ctx.effect(() => slots.inject('settings.section', () => slots.register({
            name: 'settings.section', id: 'mobile-text-width', order: 26, label: SETTINGS_LABEL,
        }, TextWidthSettings)), 'dsh-mobile-lite: text width settings page');
}

};
__modules["components/open-files-panel.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.HOST_FILES_CLOSER = exports.HOST_FILES_OPENER = void 0;
exports.openFilesPanel = openFilesPanel;
const phone_chrome_ts_1 = require("./effects/phone-chrome.js");
/** The host's own right-sidebar opener (ui-sidebar-right: ExpandButton). */
exports.HOST_FILES_OPENER = '[data-sidebar-right-expand]';
/** The host's collapse control, mounted while the right sidebar is open. */
exports.HOST_FILES_CLOSER = '[data-sidebar-right-toggle]';
/**
 * Open the file browser from a mobile control, preferring the surface the user
 * actually has.
 *
 * 1. The host's own right sidebar (`data-sidebar-right-expand`) is the current
 *    file browser: on 0.1.5 it holds the workspace tree (Files tab). The host
 *    renders its opener inside `headerCorner`, which the desktop layout hides
 *    with `display: none`, so the control exists and its click handler runs
 *    while it has no painted size — acting on it programmatically is the
 *    supported path, and forcing the corner visible would fight the very
 *    layout that hides it.
 * 2. Only when that surface is absent (hosts without ui-sidebar-right) do we
 *    fall back to the third-party explorer column, which needs its
 *    `data-aionui-explorer-open` marker; the preview sheet is yielded first
 *    because compat.css gives preview precedence over explorer.
 *
 * Returns true when the official sidebar took the action, so callers can skip
 * their own layout work (the host panel covers the frame on its own).
 */
function openFilesPanel(doc = document, frame = (0, phone_chrome_ts_1.getFrame)()) {
    // Toggle semantics, because the host swaps controls with the panel state
    // (measured on 0.1.5): while the panel is CLOSED the only opener is
    // `data-sidebar-right-expand`; once it is OPEN that element is unmounted and
    // only `data-sidebar-right-toggle` (Collapse right sidebar) remains. Acting
    // on the expand button alone was a no-op whenever the panel happened to be
    // already open — the exact "tap does nothing / position looks wrong" report.
    // Closing first also keeps the control reachable: the full-screen panel
    // covers the header, so a second tap could never reach our button.
    const closer = doc.querySelector(exports.HOST_FILES_CLOSER);
    const opener = doc.querySelector(exports.HOST_FILES_OPENER);
    const hostControl = typeof opener?.click === 'function' ? opener : closer;
    // Duck-typed on purpose: any element exposing click() acts as the control.
    if (typeof hostControl?.click === 'function') {
        hostControl.click();
        return true;
    }
    if (frame === null)
        return false;
    frame.removeAttribute('data-aionui-preview-open');
    frame.setAttribute('data-aionui-explorer-open', '');
    return false;
}

};
__modules["styles/styles.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.COMPOSER_AND_STATS_CSS = void 0;
/**
 * 提取自 dsh-web-mobile 的紧凑化输入框与统计胶囊排版规则
 */
exports.COMPOSER_AND_STATS_CSS = `/* ==========================================================================
   dsh-web-mobile: 移动端紧凑化样式（严格遵循上游 @media 媒体查询契约）
   ========================================================================== */

/* ==========================================================================
   0. 上传按钮基线样式（不受媒体查询门控）
   --------------------------------------------------------------------------
   背景：上传按钮由 effects/file-upload.ts 在 composer 卡片里注入，注入本身
   不分端；但全文件的样式此前都锁在「宽 ≤1023px 且粗指针」的 @media 里，
   桌面端一条规则都没命中，按钮就以浏览器原生 button 渲染
   （buttonface 底色 + 2px outset 边框），在浅色输入框上就是一圈黑框。
   修法：补一段两端通用的基线，尺寸与观感对齐宿主自带工具键
   [class*="_add"]（28×28、999px 胶囊），桌面端默认背景透明、只显示图标，
   hover 走 --dsw-alias-interactive-bg-hover-solid，并把原生外观彻底关掉。
   刻意不加 !important：下方 @media 段（6 / 7.11）在源顺序上更靠后，
   同特异性下依旧由移动端那套透明胶囊 + ::before/::after 规则接管，
   移动端现有观感与命中区不变。
   ========================================================================== */
[data-composer-card] [data-mobile-nav="file-upload"] {
  appearance: none;
  -webkit-appearance: none;
  box-sizing: border-box;
  display: grid;
  place-items: center;
  flex: none;
  width: 28px;
  min-width: 28px;
  max-width: 28px;
  height: 28px;
  min-height: 28px;
  max-height: 28px;
  margin: 0 0 0 -8px;
  padding: 0;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: var(--dsw-alias-label-primary, inherit);
  font: inherit;
  line-height: 1;
  cursor: pointer;
  -webkit-tap-highlight-color: transparent;
}
[data-composer-card] [data-mobile-nav="file-upload"]:hover:not(:disabled) {
  background: var(--dsw-alias-interactive-bg-hover-solid, rgba(127, 127, 127, .12));
}
[data-composer-card] [data-mobile-nav="file-upload"]:focus-visible {
  outline: var(--dsw-focus-ring-width, 2px) solid var(--dsw-focus-ring-color, var(--dsw-alias-state-business-primary, currentColor));
  outline-offset: 2px;
}
[data-composer-card] [data-mobile-nav="file-upload"]:disabled {
  opacity: .5;
  cursor: default;
}
/* 桌面端 ink 跟随宿主的 + 号（IconPlusOutlineMedium 固定 14px）；
   移动端在下方 7.11 用 !important 抬到 16px，与权限 / + 三点等距。 */
[data-composer-card] [data-mobile-nav="file-upload"] svg {
  display: block;
  flex: none;
  width: 14px;
  height: 14px;
  stroke: currentColor;
}

@media (max-width: 1023px) and (pointer: coarse) {
  /* 1. 活跃会话下的输入框紧凑化 */
  [data-phase="active"] [data-composer-card] {
    padding-top: 2px !important;
    gap: 4px !important;
  }
  [data-phase="active"] [data-composer-card] [class*="_row"] {
    padding: 0 8px !important;
  }
  [data-phase="active"] [data-composer-card] [data-composer-input],
  [data-phase="active"] [data-composer-card] [class*="_scroll"] {
    min-height: 28px !important;
    padding-top: 2px !important;
  }

  /* 2. 固定统计行：三项统计同排，扩展项按 DOM 顺序独占后续行。
     两侧弹性空轨只负责居中；中间三轨为 Activity / Usage / ContextMeter。
     整张网格仍占满 Dock，扩展项才能真正全宽，不挪动任何 React 节点。 */
  [data-composer-dock][data-mobile-stats-grid] {
    display: grid !important;
    grid-template-columns: minmax(0, 1fr) max-content minmax(0, max-content) max-content minmax(0, 1fr) !important;
    grid-auto-flow: row !important;
    gap: 4px !important;
    align-items: center !important;
    box-sizing: border-box;
    width: 100% !important;
    min-width: 0 !important;
  }
  [data-composer-dock][data-mobile-stats-grid] > [data-slot="conversation.composer.dock"] {
    display: contents !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-dock-item] {
    order: 0 !important;
    margin: 0 !important;
    min-width: 0 !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-dock-item="activity"] {
    grid-column: 2 !important;
    grid-row: 1 !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-dock-item="usage"] {
    grid-column: 3 !important;
    grid-row: 1 !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-dock-item="ring"] {
    grid-column: 4 !important;
    grid-row: 1 !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-dock-item="extension"] {
    grid-column: 1 / -1 !important;
    grid-row: auto !important;
    justify-self: stretch !important;
    width: 100% !important;
    max-width: 100% !important;
    /* 只清扩展布局根的 auto margin，保留其内部控件和弹窗布局。 */
    margin-inline: 0 !important;
  }

  /* 3. 统计胶囊排版：Activity (轮次/步数/TPS) 与 Usage (Token/缓存命中) */
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="activity"] {
    flex: 0 0 auto !important;
    width: max-content !important;
    min-width: max-content !important;
    max-width: none !important;
    font-size: 10.5px !important;
    line-height: 18px !important;
    margin-right: 0 !important;
    white-space: nowrap !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="activity"] button,
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="activity"] span,
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="activity"] svg {
    font-size: 10.5px !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="activity"] button {
    padding: 1px 5px !important;
    gap: 4px !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="activity"] svg {
    width: 13px !important;
    height: 13px !important;
    flex: 0 0 auto !important;
  }

  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="usage"] {
    flex: 0 1 auto !important;
    min-width: 0 !important;
    max-width: 100% !important;
    font-size: 10.5px !important;
    line-height: 18px !important;
    margin-right: 0 !important;
    overflow: hidden !important;
    white-space: nowrap !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="usage"] button,
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="usage"] span,
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="usage"] svg {
    font-size: 10.5px !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="usage"] button {
    padding: 1px 5px !important;
    gap: 4px !important;
    min-width: 0 !important;
    max-width: 100% !important;
    overflow: hidden !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="usage"] svg {
    width: 13px !important;
    height: 13px !important;
    flex: 0 0 auto !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="usage"] [class*="_label"],
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat="usage"] button > span {
    flex: 0 1 auto !important;
    min-width: 0 !important;
    overflow: hidden !important;
    text-overflow: ellipsis !important;
    white-space: nowrap !important;
  }

  /* 4. 彻底隐藏移动端的 · 分隔符 */
  [data-composer-dock][data-mobile-stats-grid] [data-composer-stat] [class*="_sep"] {
    display: none !important;
  }

  /* 5. 上下文用量环：固定首行，保留百分比，宽度不收缩（保留 10.5px 文本与 13px 圆环） */
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-nav="stats-ring"] {
    position: static !important;
    flex: 0 0 auto !important;
    display: inline-flex !important;
    align-items: center !important;
    width: max-content !important;
    min-width: max-content !important;
    white-space: nowrap !important;
    margin: 0 !important;
    padding: 0 !important;
    background: transparent !important;
    box-shadow: none !important;
    border: 0 !important;
    font-size: 10.5px !important;
    line-height: 18px !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-nav="stats-ring"] button,
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-nav="stats-ring"] span {
    font-size: 10.5px !important;
    line-height: 18px !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-nav="stats-ring"] button {
    padding: 1px 5px !important;
    gap: 3px !important;
    min-width: 0 !important;
    width: auto !important;
  }
  [data-composer-dock][data-mobile-stats-grid] [data-mobile-nav="stats-ring"] svg {
    display: inline-block !important;
    width: 13px !important;
    height: 13px !important;
    flex: 0 0 auto !important;
  }

  /* 6. 文件上传按钮移动端适配 */
  [data-composer-card] [data-mobile-nav="file-upload"] {
    display: inline-flex !important;
    align-items: center !important;
    justify-content: center !important;
    width: 28px !important;
    height: 28px !important;
    min-width: 28px !important;
    min-height: 28px !important;
    padding: 0 !important;
    margin: 0 !important;
    border: 0 !important;
    border-radius: var(--dsw-radius-sm, 6px) !important;
    background: transparent !important;
    color: var(--dsw-alias-label-secondary, currentColor) !important;
    cursor: pointer !important;
    flex: none !important;
    -webkit-tap-highlight-color: transparent !important;
  }

  [data-composer-card] [data-mobile-nav="file-upload"]:hover {
    background: var(--dsw-alias-interactive-bg-hover, rgba(0, 0, 0, .06)) !important;
  }

  [data-composer-card] [data-mobile-nav="file-upload"]:active {
    background: var(--dsw-alias-interactive-bg-active, rgba(0, 0, 0, .12)) !important;
  }

  [data-composer-card] [data-mobile-nav="file-upload"] svg {
    width: 14px !important;
    height: 14px !important;
    display: block !important;
    flex: none !important;
    stroke: currentColor !important;
  }

  [data-composer-card] [data-mobile-nav="file-upload"]:disabled {
    opacity: 0.38;
    cursor: default;
  }

  [data-composer-card]:not(:has(input[type=file])) [data-mobile-nav="file-upload"] {
    display: none !important;
  }

  /* ==========================================================================
     7. 输入框内部控件：尺寸 / 间距 / 收缩
        逐条移植自 dsh-web-mobile 的 layout.css.ts 中「Composer bottom row on
        mobile」与「Composer file entry」两节，按需求剔除全部上下文圆环与 TPS
        相关规则（aria-haspopup="dialog" 与 JObwrW_ 家族一律不搬）。
        本段在文件末尾：同特异性下覆盖上面第 1、6 段对 _row / 附件按钮的定义。
        宿主 0.2.2-rc.1 实测类名族：uV2eYG_（card/row/tools/modes/trailing/
        add/primary/standardControls）、iWlSmW_（权限 trigger/triggerIcon/
        triggerLabel）、7KE1Ra_（模型座位 root/trigger/triggerLabel）。
        本文件是模板字符串：注释里禁止出现反引号与美元花括号。
     ========================================================================== */

  /* 7.1 输入框内部控件行（不是框外统计行）：强制单排 + 紧凑间距 */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) {
    box-sizing: border-box;
    container-type: inline-size;
    container-name: dsh-mobile-composer;
    flex-wrap: nowrap;
    gap: 3px;
    padding-left: 6px;
    padding-right: 6px;
    /* 行内挂着绝对定位的下拉菜单，这里裁剪会把菜单切掉 */
    overflow: visible;
  }
  /* 子代理视图的 [停止][发送] 双主键，单排必溢出：只对这一形态恢复官方换行 */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]):has([class*="_primary"] ~ [class*="_primary"]) {
    flex-wrap: wrap;
  }

  /* 7.2 左侧工具道 [+][权限][📎]：保留完整占位，让宿主按真实需求折叠模型文字 */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_tools"] {
    /* observeControlRow 测量两簇的盒宽；先压缩左簇会掩盖溢出，模型不折叠。 */
    flex: 0 0 auto;
    min-width: 0;
    /* 盒间距 0：三个控件都是 28×28 盒 + 16px 图标，ink 两侧各内缩 6px，
       所以 ink 间距 = 盒间距 + 12。盒间距 0 ⇒ ink 间距 12px，
       即原版「权限 ↔ 上传附件」那一档（店主 2026-11-11：按它对齐，别更宽）。
       dsh-web-mobile 用 8px 是因为它左侧控件只有两个、且权限钮还带 ⌄，
       搬进三连排会整体发散。要更松只动这一个数值：2px ⇒ ink 14px。 */
    gap: 0;
    /* 权限下拉向上弹，裁剪会切掉菜单 */
    overflow: visible;
  }

  /* 7.3 权限模式容器：gap 归零，但不能压成零宽后与后面的上传按钮重叠 */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_tools"] > [class*="_modes"] {
    flex: 0 0 auto;
    min-width: 0;
    max-width: none;
    gap: 0;
    overflow: visible;
  }

  /* 7.4 权限触发器：宿主自带 padding:0 4px 0 8px + gap:4px，图标化后全是浪费，
         归零后 44px 盒收成约 34px。宿主的 _trigger 外面套了一层 display:contents
         包装，直接子代锚点会漏，所以这里用后代锚点。 */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_tools"] > [class*="_modes"] button[class*="_trigger"] {
    /* 必须是 0 0 auto：给 flex-grow 会把按钮拉宽，图标与 ⌄ 被推到两端，
       中间凭空多出一道空当（真机 2026-11-11 实测约 18px）。 */
    flex: 0 0 auto;
    min-width: 28px;
    max-width: 100%;
    display: flex !important;
    justify-content: center;
    overflow: hidden;
    padding: 0 !important;
    gap: 0 !important;
  }

  /* 7.5 权限文字可省略：屏幕变窄时先掉字，再把宽度让给模型胶囊 */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_tools"] > [class*="_modes"] [class*="_trigger"] [class*="_triggerLabel"] {
    flex: 1 1 auto;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap !important;
  }

  /* 7.6 权限图标 14 → 16px，与 + / 📎 视觉对齐。箭头不在 triggerIcon 内，
         不会被一起放大；盒子 28×28 不变（16 仍有余量）。 */
  [data-composer-card] [class*="_modes"] [class*="_triggerIcon"] svg {
    width: 16px !important;
    height: 16px !important;
    flex: 0 0 auto;
  }

  /* 7.7 极窄屏（< 360px）：只留盾牌图标，文字整体隐藏 */
  @container dsh-mobile-composer (max-width: 359px) {
    [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_tools"] > [class*="_modes"] [class*="_trigger"] [class*="_triggerLabel"] {
      display: none !important;
    }
  }

  /* 7.8 非 trigger 座位（如实时计划 chip）：保留固有宽度，别被压成图标大小 */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_tools"] > [class*="_modes"] > :not([class*="_trigger"]) {
    flex: 0 1 auto;
    min-width: 34px;
    max-width: max-content;
    overflow: visible;
  }
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_tools"] > [class*="_modes"] > [class*="_wrap"] > [class*="_chip"] {
    max-width: 100%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap !important;
  }

  /* 7.9 左簇所有控件都保留占位（包括权限容器和注入的上传按钮），
         不能由这条后置规则再次打开权限容器的收缩；右簇内部规则保持不变。 */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_tools"] > :not([class*="_add"]) {
    flex-shrink: 0;
  }
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_trailing"] > :not([class*="_primary"]) {
    flex-shrink: 1;
    min-width: 0;
  }
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_tools"] > [class*="_add"] {
    flex: none;
  }
  /* + 号图标宿主写死 14px（IconPlusOutlineMedium size:14），而权限与 📎 都是 16px。
     盒子都是 28×28 时，ink 宽度差 2px 会让 ink 间距差 1~2px（21 vs 20），
     统一到 16 之后左簇三点等距。盒子尺寸不变，触控区不受影响。 */
  [data-composer-card] [class*="_add"] svg {
    width: 16px !important;
    height: 16px !important;
  }
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_trailing"] > [class*="_primary"] {
    flex: none;
  }

  /* 7.10 右簇（模型胶囊 + 发送键）焊在右缘：整簇 flex-end 兜底，
          余量由模型根节点的 margin-left:auto 吸收（自适应留白永远落在工具道与胶囊之间） */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_trailing"]:not([class*="_trailingActive"]) {
    /* 语音活动态保留宿主 flex:1 的整行布局，以下仅用于普通输入态。
       必须是 none（宿主原值），不能用 dsh-web-mobile 的 1 1 auto：
       宿主 0.2.2 的 observeControlRow 用「子元素真实宽度之和 vs 可用宽度」来判定
       是否切 data-model-compact（模型文字塌成图标）。车道一旦可增长/可压缩，
       量出来的 needed 永远约等于 available，判定恒为"装得下"，文字改用省略号收场，
       于是出现「有时图标、有时完整、有时半截」的抖动。flex:none 让判定回到干净的二分。
       贴右由行的 space-between（宿主）+ margin-left:auto 保证，不依赖 flex-grow。 */
    flex: none;
    min-width: 0;
    gap: 3px;
    overflow: visible;
    justify-content: flex-end;
  }
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_trailing"]:has([class*="_trigger"][aria-haspopup="menu"]) > :first-child {
    margin-left: auto;
  }
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_trailing"] [class*="_root"]:has(> [class*="_trigger"][aria-haspopup="menu"]) {
    flex: 0 1 auto;
    min-width: 0;
    margin-left: auto;
    /* 原版的 -4px 是为紧贴上下文环做的补偿；本插件行内没有环，回到 0，
       与发送键之间只留车道 gap 3px */
    margin-right: 0;
    overflow: visible;
  }
  @container dsh-mobile-composer (max-width: 359px) {
    [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_trailing"] [class*="_root"]:has(> [class*="_trigger"][aria-haspopup="menu"]) {
      flex-basis: auto;
    }
  }
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_trailing"] [class*="_root"]:has(> [class*="_trigger"][aria-haspopup="menu"]) > [class*="_trigger"] {
    display: flex !important;
    width: 100%;
    max-width: 100%;
    min-width: 0;
    overflow: hidden;
  }
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_trailing"] [class*="_root"]:has(> [class*="_trigger"][aria-haspopup="menu"]) > [class*="_trigger"] > [class*="_triggerLabel"] {
    flex: 1 1 auto;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap !important;
  }
  /* 右簇里非模型的座位（如麦克风）保持固有尺寸 */
  [data-phase] [data-composer-card]:has(textarea, [data-composer-input]) [class*="_row"]:has([class*="_trailing"]) > [class*="_trailing"] [class*="_root"]:has(> [class*="_trigger"]):not(:has(> [class*="_trigger"][aria-haspopup="menu"])) {
    flex: 0 0 auto;
  }

  /* 7.11 附件按钮 📎：与左簇另外两个控件统一到宿主的 28×28 节奏。
         历史：原本照搬 dsh-web-mobile 的 34×34 触控盒 + margin-left:-11px。
         那套数值在它那里成立，是因为它左侧只有 📎 自己、且同一行的发送键
         本身是 34×34；搬进「[+][权限][📎]」三连排后立刻暴露两个问题：
           · 盒子 34 而 + 与权限都是 28，_tools 是 align-items:center，
             于是 📎 上下各多出 3px（高度看着不齐）；
           · -11px 是给「权限钮还带 ⌄、盒宽约 34-36」准备的补偿，
             权限钮收成 28 且去掉 ⌄ 之后它过量，把 📎 拽近 9px
             （ink 间距：+ → 权限 21px，权限 → 📎 只有 12px）。
         现在：盒 28×28、margin 归零、视觉胶囊铺满 28（与 + 同大），
         触控区由 ::after 外扩 4px 保住 36×36 —— 视觉小、手指好按，原意不丢。 */
  [data-composer-card] [data-mobile-nav="file-upload"] {
    flex: 0 0 auto !important;
    width: 28px !important;
    min-width: 28px !important;
    max-width: 28px !important;
    height: 28px !important;
    min-height: 28px !important;
    max-height: 28px !important;
    padding: 0 !important;
    margin: 0 !important;
    position: relative !important;
    display: grid !important;
    place-items: center;
    border: 0 !important;
    border-radius: 8px;
    background: transparent;
    color: inherit;
    cursor: pointer;
    -webkit-tap-highlight-color: transparent;
  }
  [data-composer-card] [data-mobile-nav="file-upload"] svg {
    width: 16px !important;
    height: 16px !important;
    display: block !important;
    flex: none !important;
    stroke: currentColor !important;
  }
  /* 视觉胶囊铺满 28×28，与 + 号的悬停胶囊同尺寸（inset 0，不再缩 3px） */
  [data-composer-card] [data-mobile-nav="file-upload"]::before {
    content: '';
    position: absolute;
    inset: 0;
    border-radius: 999px;
    background: transparent;
    transition: background .12s ease;
  }
  [data-composer-card] [data-mobile-nav="file-upload"]:hover::before,
  [data-composer-card] [data-mobile-nav="file-upload"]:active::before {
    background: var(--dsw-alias-interactive-bg-hover, rgba(0, 0, 0, .06));
  }
  /* 命中区外扩：::after 属于按钮本身，一起参与命中测试，视觉完全不变。
     盒间距已经是 0，所以只外扩 2px（28 → 32px），再多就会盖住左侧权限钮的点击区。 */
  [data-composer-card] [data-mobile-nav="file-upload"]::after {
    content: '';
    position: absolute;
    inset: -2px;
    border-radius: 12px;
  }

  /* 7.12 输入区宿主自己渲染的功能键不再叠灰胶囊（宿主已有 :hover 底色），
          只压掉浏览器默认的淡蓝 tap 高亮 */
  [data-composer-card] button,
  [data-composer-card] [role="button"],
  [data-composer-card] [tabindex] {
    -webkit-tap-highlight-color: transparent;
  }

  /* 7.13 权限控件收成「一个图标」。
         宿主结构（dsh-client-ui-permission-presets 0.2.2-rc.1）是
           button.iWlSmW_trigger > span[triggerIcon 14px] + span[triggerLabel] + span[chevron]
         文字标签宿主自己在 @container (width<=460px) 里已经隐藏，剩下的 ⌄ 只是视觉噪音。
         这里把触发器钉成 28×28 方形（与 + 同尺寸）、内容居中、⌄ 隐藏。
         作用域刻意跟着宿主的 460px 门槛：更宽的屏幕上文字标签还在，箭头要留着当提示。
         锚点用「_modes 里的 button[class*=_trigger]」，不用 iWlSmW_ 哈希；
         模型触发器的 class 里也有 _trigger，但它带 aria-haspopup=menu，这里排除掉，
         两者不会互相误伤（权限触发器没有 aria-haspopup，实测 2026-11-11）。 */
  @container dsh-mobile-composer (max-width: 460px) {
    [data-composer-card] [class*="_modes"] button[class*="_trigger"]:not([aria-haspopup="menu"]) {
      flex: 0 0 auto !important;
      width: 28px !important;
      min-width: 28px !important;
      max-width: 28px !important;
      height: 28px !important;
      padding: 0 !important;
      gap: 0 !important;
      justify-content: center;
    }
    [data-composer-card] [class*="_modes"] button[class*="_trigger"]:not([aria-haspopup="menu"]) > [class*="_chevron"] {
      display: none !important;
    }
  }
}
`;

};
__modules["styles/sidebar-mask.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.SIDEBAR_MASK_CSS = void 0;
/**
 * 左侧栏抽屉遮罩：只去掉底色与背景模糊。
 * 保留遮罩的命中区域及官方点击收起逻辑。
 */
exports.SIDEBAR_MASK_CSS = `
[data-sidebar-drawer] > [data-sidebar-mask] {
  background: transparent !important;
  backdrop-filter: none !important;
  -webkit-backdrop-filter: none !important;
}
`;

};
__modules["index.js"] = function (require, module, exports) {
"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.inject = void 0;
exports.apply = apply;
const phone_chrome_ts_1 = require("./effects/phone-chrome.js");
const stats_line_ts_1 = require("./effects/stats-line.js");
const sidebar_swipe_ts_1 = require("./effects/sidebar-swipe.js");
const file_upload_ts_1 = require("./effects/file-upload.js");
const text_width_ts_1 = require("./effects/text-width.js");
const open_files_panel_ts_1 = require("./components/open-files-panel.js");
const styles_ts_1 = require("./styles/styles.js");
const sidebar_mask_ts_1 = require("./styles/sidebar-mask.js");
exports.inject = ['layout'];
function apply(ctx) {
    ctx.effect(() => {
        const tagId = 'dsh-mobile-lite-styles';
        for (const stale of document.querySelectorAll(`style[data-plugin-css="${tagId}"]`)) {
            stale.remove();
        }
        const style = document.createElement('style');
        style.dataset.pluginCss = tagId;
        style.textContent = `${styles_ts_1.COMPOSER_AND_STATS_CSS}\n${sidebar_mask_ts_1.SIDEBAR_MASK_CSS}`;
        document.head.appendChild(style);
        return () => {
            style.remove();
        };
    }, 'dsh-mobile-lite: inject styles');
    (0, text_width_ts_1.installTextWidth)(ctx);
    (0, phone_chrome_ts_1.installMobileEffect)(ctx, 'dsh-mobile-lite: stats-line task', () => {
        const statsTask = (0, stats_line_ts_1.createStatsLineTask)();
        statsTask.ensure();
        return () => {
            statsTask.dispose();
        };
    });
    (0, sidebar_swipe_ts_1.installSidebarSwipe)(ctx, () => (0, open_files_panel_ts_1.openFilesPanel)());
    (0, file_upload_ts_1.installFileUpload)(ctx);
}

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
