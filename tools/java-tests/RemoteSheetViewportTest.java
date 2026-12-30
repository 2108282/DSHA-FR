package com.deepseekharness.app.ui;

/** Deterministic layout passes, not a substitute for Android/WebView device testing. */
public final class RemoteSheetViewportTest {
    public static void main(String[] args) {
        manualRemoteSwitch();
        SheetWebLifecycle lifecycle = new SheetWebLifecycle();
        View sheet = new View();
        WebView web = new WebView(), local = new WebView();
        lifecycle.setForeground(web); // Cold navigation alone does not start recovery.
        web.assertIdle();

        web.attached = false;
        lifecycle.remoteShown(web, sheet);
        assert web.tree.draw == null;
        web.attached = true;
        web.attach.onViewAttachedToWindow(web);
        web.focus = false;
        assert web.frame(2200) && web.requests == 0;
        sheet.translationY = 15;
        web.focus = true;
        web.tree.focus.onWindowFocusChanged(true);
        assert web.frame(2200) && web.requests == 0;
        sheet.translationY = 0;
        assert web.frame(2200) && web.requests == 0;
        web.completeVisual();
        assert web.frame(2200) && web.requests == 1 && web.height == 2193;
        assert !web.frame(2200) && web.height == 2190; // 2.75 density, transient frame not drawn
        assert web.frame(1700) && web.height == 1693; // current parent, not a stale height
        web.assertIdle();
        assert web.frame(1700) && web.requests == 2;

        for (int mode = 0; mode < 3; mode++) {
            lifecycle.setForeground(web);
            lifecycle.remoteShown(web, sheet);
            assert web.frame(2200);
            web.completeVisual();
            assert web.frame(2200) && web.lp.bottomMargin == 10;
            if (mode == 0) lifecycle.pause();
            if (mode == 1) lifecycle.switchSlot(local);
            if (mode == 2) web.attach.onViewDetachedFromWindow(web);
            web.assertIdle();
            local.assertIdle();
        }

        int before = web.requests;
        web.insets.ime = true;
        lifecycle.remoteShown(web, sheet);
        assert web.frame(1300);
        web.assertIdle();
        web.insets.ime = false;
        web.shown = false; // file preview covering a hidden chat
        lifecycle.remoteShown(web, sheet);
        assert web.frame(2200);
        web.assertIdle();
        assert web.requests == before;
        System.out.println("RemoteSheetViewportTest: OK");
    }

    private static void manualRemoteSwitch() {
        SheetWebLifecycle lifecycle = new SheetWebLifecycle();
        View sheet = new View();
        WebView local = new WebView(), remote = new WebView();
        lifecycle.setForeground(remote);
        remote.shown = false;
        lifecycle.switchSlot(local);
        lifecycle.pause();
        lifecycle.setForeground(local); // Return to local, not remote.
        for (int i = 0; i < 60; i++) assert local.frame(2200);
        assert local.requests == 0 && remote.requests == 0 && remote.visuals.isEmpty();
        local.assertIdle();
        remote.assertIdle();

        // Only the button switches the active WebView. No second Activity resume or focus change.
        remote.shown = true;
        lifecycle.switchSlot(remote);
        lifecycle.remoteShown(remote, sheet);
        for (int i = 0; i < 10; i++) assert remote.frame(2200);
        assert remote.visuals.size() == 1 && remote.requests == 0 && remote.tree.draw == null;
        remote.completeVisual();
        assert remote.frame(2200) && remote.requests == 1 && remote.height == 2193;
        assert !remote.frame(2200) && remote.height == 2190;
        assert remote.frame(2200) && remote.height == 2193 && remote.requests == 2;
        remote.assertIdle();

        // An old renderer response must not unlock a later selection of the same cached WebView.
        for (int i = 0; i < 2; i++) {
            lifecycle.switchSlot(local);
            lifecycle.switchSlot(remote);
            lifecycle.remoteShown(remote, sheet);
            assert remote.frame(2200);
        }
        assert remote.visuals.size() == 2;
        remote.completeVisual();
        assert remote.frame(2200) && remote.requests == 2 && remote.tree.draw == null;
        lifecycle.pause();
        remote.completeVisual();
        remote.assertIdle();
        local.assertIdle();
    }
}

class ViewTreeObserver {
    interface OnPreDrawListener { boolean onPreDraw(); }
    interface OnWindowFocusChangeListener { void onWindowFocusChanged(boolean hasFocus); }
    OnPreDrawListener draw;
    OnWindowFocusChangeListener focus;
    boolean isAlive() { return true; }
    void addOnPreDrawListener(OnPreDrawListener l) { assert draw == null; draw = l; }
    void removeOnPreDrawListener(OnPreDrawListener l) { assert draw == null || draw == l; draw = null; }
    void addOnWindowFocusChangeListener(OnWindowFocusChangeListener l) { assert focus == null; focus = l; }
    void removeOnWindowFocusChangeListener(OnWindowFocusChangeListener l) { assert focus == l; focus = null; }
}

class ViewGroup {
    static class LayoutParams { static final int MATCH_PARENT = -1; int height = MATCH_PARENT; }
    static class MarginLayoutParams extends LayoutParams { int bottomMargin = 7; }
}

class WindowInsets {
    static class Type { static int ime() { return 8; } }
    boolean ime;
    boolean isVisible(int type) { assert type == Type.ime(); return ime; }
}

class WebView extends View {
    abstract static class VisualStateCallback { public abstract void onComplete(long id); }
    final java.util.ArrayDeque<Runnable> visuals = new java.util.ArrayDeque<>();
    boolean resumed, foreground;
    void onResume() { resumed = true; }
    void resumeTimers() { assert resumed; }
    void onPause() { resumed = false; }
    void evaluateJavascript(String script, Object callback) { foreground = script.contains("dsha:foreground"); }
    void postVisualStateCallback(long id, VisualStateCallback callback) {
        assert shown && attached && focus && resumed && foreground;
        visuals.add(() -> callback.onComplete(id));
    }
    void completeVisual() { visuals.remove().run(); }
}

class View {
    interface OnAttachStateChangeListener {
        void onViewAttachedToWindow(View v);
        void onViewDetachedFromWindow(View v);
    }
    final ViewTreeObserver tree = new ViewTreeObserver();
    final WindowInsets insets = new WindowInsets();
    final ViewGroup.MarginLayoutParams lp = new ViewGroup.MarginLayoutParams();
    OnAttachStateChangeListener attach;
    boolean attached = true, focus = true, shown = true, requested;
    int height, requests;
    float translationY, density = 2.75f;
    boolean frame(int parentHeight) {
        height = parentHeight - lp.bottomMargin;
        requested = false;
        return tree.draw == null || tree.draw.onPreDraw();
    }
    void assertIdle() {
        assert lp.bottomMargin == 7 && attach == null && tree.draw == null && tree.focus == null;
    }
    void addOnAttachStateChangeListener(OnAttachStateChangeListener l) { assert attach == null; attach = l; }
    void removeOnAttachStateChangeListener(OnAttachStateChangeListener l) { assert attach == l; attach = null; }
    boolean isAttachedToWindow() { return attached; }
    boolean hasWindowFocus() { return focus; }
    boolean isShown() { return shown; }
    boolean isLayoutRequested() { return requested; }
    float getTranslationY() { return translationY; }
    int getHeight() { return height; }
    ViewGroup.LayoutParams getLayoutParams() { return lp; }
    ViewTreeObserver getViewTreeObserver() { return tree; }
    WindowInsets getRootWindowInsets() { return insets; }
    View getResources() { return this; }
    View getDisplayMetrics() { return this; }
    void requestLayout() { requested = true; requests++; }
    void invalidate() { }
}
