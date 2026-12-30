package com.deepseekharness.app.ui;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.webkit.WebView;

/** 已加载的远端抽屉重新可见时，给复用的 WebView 一次真实的尺寸变化。仅在主线程使用。 */
final class RemoteSheetViewport implements ViewTreeObserver.OnPreDrawListener,
        ViewTreeObserver.OnWindowFocusChangeListener, View.OnAttachStateChangeListener {
    private WebView web;
    private View sheet;
    private ViewGroup.MarginLayoutParams adjusted;
    private int originalMargin;
    private long visualRequestId;
    private boolean visualReady;

    void bind(WebView web, View cachedRemoteSheet) {
        cancel();
        if (web == null || cachedRemoteSheet == null) return;
        this.web = web;
        this.sheet = cachedRemoteSheet;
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
    }

    @Override public void onViewDetachedFromWindow(View view) {
        cancel();
    }

    @Override public boolean onPreDraw() {
        if (web == null) return true;
        if (adjusted != null) {
            // WebView 已收到 onSizeChanged。跳过临时尺寸的绘制，下一帧按父容器的最新高度布局。
            cancel();
            return false;
        }
        if (!web.isShown()) {
            cancel();
            return true;
        }
        // 本机切远端时窗口通常早已获焦，不能把窗口就绪当成网页渲染就绪。
        if (!web.hasWindowFocus() || sheet.getTranslationY() != 0f || web.isLayoutRequested()) {
            return true;
        }
        WindowInsets insets = web.getRootWindowInsets();
        int delta = (int) Math.ceil(web.getResources().getDisplayMetrics().density);
        if (insets == null || insets.isVisible(WindowInsets.Type.ime()) || web.getHeight() <= delta
                || !(web.getLayoutParams() instanceof ViewGroup.MarginLayoutParams lp)
                || lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
            cancel();
            return true;
        }
        if (!visualReady) {
            // 先让恢复后的远端按正常尺寸显示。等待 Chromium 的绘制信号，不反复监听每帧。
            web.getViewTreeObserver().removeOnPreDrawListener(this);
            web.postVisualStateCallback(++visualRequestId, new WebView.VisualStateCallback() {
                @Override public void onComplete(long requestId) {
                    // 切回本机、退后台或再次切入同一个 WebView 后，旧回调不再有效。
                    if (web == null || requestId != visualRequestId) return;
                    visualReady = true;
                    web.getViewTreeObserver().addOnPreDrawListener(RemoteSheetViewport.this);
                    web.invalidate();
                }
            });
            return true;
        }
        // 同尺寸 requestLayout 不触发 Chromium 视口更新。只缩短远端子视图约 1dp，
        // 不改抽屉档位、键盘占位、网页 DOM 或聊天记录的滚动位置。
        adjusted = lp;
        originalMargin = lp.bottomMargin;
        lp.bottomMargin += delta;
        web.requestLayout();
        return true;
    }

    void cancel() {
        if (web == null) return;
        visualRequestId++;
        visualReady = false;
        web.removeOnAttachStateChangeListener(this);
        ViewTreeObserver observer = web.getViewTreeObserver();
        if (observer.isAlive()) {
            observer.removeOnPreDrawListener(this);
            observer.removeOnWindowFocusChangeListener(this);
        }
        // 切槽、退后台或换绑 Activity 都可能打断两次布局，不能把临时边距留给缓存实例。
        if (adjusted != null) {
            adjusted.bottomMargin = originalMargin;
            if (web.getLayoutParams() == adjusted) web.requestLayout();
            adjusted = null;
        }
        web = null;
        sheet = null;
    }
}
