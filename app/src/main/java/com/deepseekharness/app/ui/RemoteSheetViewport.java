package com.deepseekharness.app.ui;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.webkit.WebView;

/** 复用横条拖动的卡片布局变化，保留 WebView 缓存和用户选择的高度档位。仅在主线程使用。 */
final class RemoteSheetViewport implements ViewTreeObserver.OnPreDrawListener,
        ViewTreeObserver.OnWindowFocusChangeListener, View.OnAttachStateChangeListener {
    // 仅用于异常兜底，不以定时器作为绘制成功的依据。
    private static final int RESTORE_LIMIT_MS = 350;
    private WebView web;
    private View sheet;
    private ViewGroup.LayoutParams adjusted;
    private int originalHeight, temporaryHeight;
    private Runnable frameCommitted;
    private long visualRequestId;
    private boolean visualReady;
    private String measurement = "未触发";

    String measurement() { return measurement; }

    void reset() {
        cancel();
        measurement = "未触发";
    }

    void bind(WebView web, View cachedRemoteSheet) {
        cancel();
        if (web == null || cachedRemoteSheet == null) return;
        this.web = web;
        this.sheet = cachedRemoteSheet;
        measurement = "等窗口";
        web.addOnAttachStateChangeListener(this);
        if (web.isAttachedToWindow()) onViewAttachedToWindow(web);
    }

    @Override public void onViewAttachedToWindow(View view) {
        ViewTreeObserver observer = view.getViewTreeObserver();
        observer.addOnWindowFocusChangeListener(this);
        observer.addOnPreDrawListener(this);
        view.invalidate();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        if (hasFocus && web != null) web.invalidate();
        if (!hasFocus && adjusted != null) cancel();
    }

    @Override public void onViewDetachedFromWindow(View view) {
        cancel();
    }

    @Override public boolean onPreDraw() {
        if (web == null) return true;
        if (!web.isShown() || (adjusted != null && !ownsHeight())) {
            cancel();
            return true;
        }
        WindowInsets insets = web.getRootWindowInsets();
        if (insets != null && insets.isVisible(WindowInsets.Type.ime())) {
            measurement = "键盘";
            cancel();
            return true;
        }
        if (!web.hasWindowFocus() || Math.abs(sheet.getTranslationY()) > 0.5f || insets == null
                || web.isLayoutRequested() || sheet.isLayoutRequested() || web.getHeight() <= 0) {
            return true;
        }
        if (adjusted != null && sheet.getHeight() != temporaryHeight) return true;
        if (!visualReady) {
            // 在原高和缩短后的高度分别等一次 Chromium，窗口获焦不等于网页已可绘制。
            if (adjusted == null) measurement = "等网页";
            waitForVisual();
        } else if (adjusted == null) {
            shrinkSheet();
        } else {
            waitForFrame();
        }
        return true;
    }

    private void waitForVisual() {
        web.getViewTreeObserver().removeOnPreDrawListener(this);
        // 失去视口的渲染器可能要等尺寸发生变化才返回首个回调，不能互相等待。
        if (adjusted == null) sheet.postDelayed(startWithoutSignal, RESTORE_LIMIT_MS);
        web.postVisualStateCallback(++visualRequestId, new WebView.VisualStateCallback() {
            @Override public void onComplete(long id) {
                if (web == null || id != visualRequestId) return;
                sheet.removeCallbacks(startWithoutSignal);
                resumePreDraw();
            }
        });
    }

    private final Runnable startWithoutSignal = () -> {
        if (web == null || adjusted != null) return;
        visualRequestId++;
        resumePreDraw();
    };

    private void resumePreDraw() {
        visualReady = true;
        web.getViewTreeObserver().addOnPreDrawListener(this);
        web.invalidate();
    }

    private void waitForFrame() {
        // 不在 pre-draw 撤销尺寸或跳帧。硬件加速等帧提交；软件绘制等下一次动画帧。
        ViewTreeObserver observer = web.getViewTreeObserver();
        observer.removeOnPreDrawListener(this);
        int resized = web.getHeight();
        long id = visualRequestId;
        frameCommitted = () -> {
            if (id != visualRequestId || web == null) return;
            measurement += "→" + resized;
            cancel();
        };
        if (web.isHardwareAccelerated()) observer.registerFrameCommitCallback(frameCommitted);
        else web.postOnAnimation(frameCommitted);
    }

    private final Runnable timeout = () -> {
        measurement += "超时";
        cancel();
    };

    private void shrinkSheet() {
        ViewGroup.LayoutParams lp = sheet.getLayoutParams();
        int delta = (int) Math.ceil(2 * web.getResources().getDisplayMetrics().density);
        if (lp == null || lp.height <= delta || lp.height != sheet.getHeight() || web.getHeight() <= delta) {
            measurement = "尺寸未就绪";
            cancel();
            return;
        }
        visualReady = false;
        measurement = Integer.toString(web.getHeight());
        adjusted = lp;
        originalHeight = lp.height;
        temporaryHeight = originalHeight - delta;
        sheet.postDelayed(timeout, RESTORE_LIMIT_MS);
        // 与横条拖动相同，改变底部对齐的整张卡片，让带权重的 webContainer 一起重排。
        lp.height = temporaryHeight;
        sheet.setLayoutParams(lp);
    }

    private boolean ownsHeight() {
        return sheet.getLayoutParams() == adjusted && adjusted.height == temporaryHeight;
    }

    void onManualResize(View card) {
        if (card == sheet) cancel();
    }

    private void cancel() {
        if (web == null) return;
        visualRequestId++;
        visualReady = false;
        sheet.removeCallbacks(startWithoutSignal);
        web.removeOnAttachStateChangeListener(this);
        ViewTreeObserver observer = web.getViewTreeObserver();
        if (observer.isAlive()) {
            observer.removeOnPreDrawListener(this);
            observer.removeOnWindowFocusChangeListener(this);
            if (frameCommitted != null) observer.unregisterFrameCommitCallback(frameCommitted);
        }
        if (frameCommitted != null) {
            web.removeCallbacks(frameCommitted);
            frameCommitted = null;
        }
        if (adjusted != null) {
            sheet.removeCallbacks(timeout);
            // 拖动或键盘重排可能已写入新高度，不覆盖其他操作的布局。
            if (ownsHeight()) {
                adjusted.height = originalHeight;
                sheet.setLayoutParams(adjusted);
            }
            adjusted = null;
        }
        web = null;
        sheet = null;
    }
}
