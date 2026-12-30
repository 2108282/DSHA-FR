package com.deepseekharness.app.ui;

/** Deterministic layout passes, not a substitute for Android/WebView device testing. */
public final class RemoteSheetViewportTest {
    public static void main(String[] args) {
        manualRemoteSwitch(true);
        manualRemoteSwitch(false);
        stalledRenderer();
        interruptResize();
        SheetWebLifecycle lifecycle = new SheetWebLifecycle();
        View sheet = new View();
        sheet.lp.height = 2200;
        WebView web = new WebView();
        lifecycle.setForeground(web); // Cold navigation alone does not start recovery.
        web.assertIdle();

        web.attached = false;
        lifecycle.remoteShown(web, sheet);
        assert web.tree.draw == null;
        web.attached = true;
        web.attach.onViewAttachedToWindow(web);
        web.focus = false;
        assert web.frame(sheet) && web.visuals.isEmpty();
        sheet.translationY = 15;
        web.focus = true;
        web.tree.focus.onWindowFocusChanged(true);
        assert web.frame(sheet) && web.visuals.isEmpty();
        sheet.translationY = 0;
        assert web.frame(sheet) && sheet.requests == 0;
        web.completeVisual();
        assert web.frame(sheet) && sheet.requests == 1;
        sheet.lp.height = 1700; // A competing sheet layout must win, even on the same LayoutParams.
        assert web.frame(sheet) && web.height == 1493 && sheet.lp.height == 1700;
        web.assertIdle();

        int before = sheet.requests;
        web.insets.ime = true;
        lifecycle.remoteShown(web, sheet);
        assert web.frame(sheet);
        web.assertIdle();
        web.insets.ime = false;
        web.shown = false; // file preview covering a hidden chat
        lifecycle.remoteShown(web, sheet);
        assert web.frame(sheet);
        web.assertIdle();
        assert sheet.requests == before;
        System.out.println("RemoteSheetViewportTest: OK");
    }

    private static void manualRemoteSwitch(boolean hardware) {
        SheetWebLifecycle lifecycle = new SheetWebLifecycle();
        View sheet = new View();
        sheet.lp.height = 2200;
        WebView local = new WebView(), remote = new WebView();
        remote.hardware = hardware;
        lifecycle.setForeground(remote);
        remote.shown = false;
        lifecycle.switchSlot(local);
        lifecycle.pause();
        lifecycle.setForeground(local); // Return to local, not remote.
        for (int i = 0; i < 60; i++) assert local.frame(sheet);
        assert sheet.requests == 0 && remote.visuals.isEmpty();
        local.assertIdle();
        remote.assertIdle();

        // Only the button switches the active WebView. No second Activity resume or focus change.
        remote.shown = true;
        lifecycle.switchSlot(remote);
        lifecycle.remoteShown(remote, sheet);
        for (int i = 0; i < 10; i++) assert remote.frame(sheet);
        assert remote.visuals.size() == 1 && sheet.requests == 0 && remote.tree.draw == null;
        remote.completeVisual();
        assert remote.frame(sheet) && sheet.requests == 1 && remote.height == 1993;
        assert sheet.lp.height == 2194 && remote.lp.bottomMargin == 7;
        // The smaller layout must survive into an allowed draw AND the following renderer signal.
        for (int i = 0; i < 3; i++) assert remote.frame(sheet) && remote.height == 1987;
        assert sheet.lp.height == 2194 && remote.visuals.size() == 1;
        remote.completeVisual();
        assert remote.frame(sheet) && remote.height == 1987 && sheet.lp.height == 2194;
        if (hardware) remote.tree.commit.run();
        else remote.nextFrame.run();
        assert remote.frame(sheet) && remote.height == 1993 && sheet.requests == 2;
        assert sheet.delayed == null && remote.requests == 0;
        remote.assertIdle();

        // An old renderer response must not unlock a later selection of the same cached WebView.
        for (int i = 0; i < 2; i++) {
            lifecycle.switchSlot(local);
            lifecycle.switchSlot(remote);
            lifecycle.remoteShown(remote, sheet);
            assert remote.frame(sheet);
        }
        assert remote.visuals.size() == 2;
        remote.completeVisual();
        assert remote.frame(sheet) && sheet.requests == 2 && remote.tree.draw == null;
        lifecycle.pause();
        remote.completeVisual();
        remote.assertIdle();
        local.assertIdle();
    }

    private static void stalledRenderer() {
        RemoteSheetViewport viewport = new RemoteSheetViewport();
        View sheet = new View();
        sheet.lp.height = 2200;
        WebView remote = new WebView();
        remote.resumed = remote.foreground = true;
        viewport.bind(remote, sheet);
        assert remote.frame(sheet) && sheet.delayed != null;
        sheet.fireTimer(); // Initial visual state is stuck until the sheet actually resizes.
        assert remote.frame(sheet) && sheet.lp.height == 2194;
        assert remote.frame(sheet) && remote.visuals.size() == 2;
        remote.completeVisual(); // Late initial callback cannot release the smaller layout.
        assert remote.tree.draw == null && sheet.lp.height == 2194;
        remote.completeVisual();
        assert remote.frame(sheet);
        remote.tree.commit.run();
        assert sheet.lp.height == 2200 && sheet.delayed == null;
        assert viewport.measurement().equals("1993→1987");
        viewport.reset();
        assert viewport.measurement().equals("未触发");
        remote.assertIdle();
    }

    private static void interruptResize() {
        for (String mode : new String[]{"pause", "local", "detach", "drag", "timeout", "focus", "ime", "lateFrame"}) {
            SheetWebLifecycle lifecycle = new SheetWebLifecycle();
            View sheet = new View();
            sheet.lp.height = 2200;
            WebView remote = new WebView();
            lifecycle.setForeground(remote);
            lifecycle.remoteShown(remote, sheet);
            assert remote.frame(sheet);
            remote.completeVisual();
            assert remote.frame(sheet) && sheet.lp.height == 2194 && sheet.delayed != null;
            if (mode.equals("ime")) remote.insets.ime = true;
            assert remote.frame(sheet);
            switch (mode) {
                case "pause" -> lifecycle.pause();
                case "local" -> lifecycle.switchSlot(new WebView());
                case "detach" -> remote.attach.onViewDetachedFromWindow(remote);
                case "drag" -> lifecycle.onManualResize(sheet);
                case "timeout" -> sheet.fireTimer();
                case "focus" -> remote.tree.focus.onWindowFocusChanged(false);
                case "lateFrame" -> {
                    remote.completeVisual();
                    assert remote.frame(sheet);
                    Runnable stale = remote.tree.commit;
                    lifecycle.onManualResize(sheet);
                    assert sheet.lp.height == 2200;
                    sheet.lp.height = 1750;
                    stale.run();
                    assert sheet.lp.height == 1750;
                }
            }
            if (!mode.equals("lateFrame")) assert sheet.lp.height == 2200 : mode;
            assert sheet.delayed == null : mode;
            while (!remote.visuals.isEmpty()) remote.completeVisual();
            remote.assertIdle();
        }
    }
}

class ViewTreeObserver {
    interface OnPreDrawListener { boolean onPreDraw(); }
    interface OnWindowFocusChangeListener { void onWindowFocusChanged(boolean hasFocus); }
    OnPreDrawListener draw;
    OnWindowFocusChangeListener focus;
    Runnable commit;
    void registerFrameCommitCallback(Runnable r) { assert commit == null; commit = r; }
    boolean unregisterFrameCommitCallback(Runnable r) {
        if (commit != r) return false;
        commit = null;
        return true;
    }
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
    boolean hardware = true;
    Runnable delayed, nextFrame;
    boolean frame(View sheet) {
        sheet.height = sheet.lp.height;
        sheet.requested = false;
        height = sheet.height - 200 - lp.bottomMargin; // Fixed header, then a weight=1 container.
        requested = false;
        return tree.draw == null || tree.draw.onPreDraw();
    }
    void assertIdle() {
        assert lp.bottomMargin == 7 && attach == null && tree.draw == null && tree.focus == null;
        assert tree.commit == null && nextFrame == null && delayed == null;
    }
    boolean isHardwareAccelerated() { return hardware; }
    void postOnAnimation(Runnable r) { nextFrame = r; }
    boolean postDelayed(Runnable r, long ms) {
        assert delayed == null && ms > 0 && ms < 1000;
        delayed = r;
        return true;
    }
    void fireTimer() { Runnable task = delayed; delayed = null; task.run(); }
    boolean removeCallbacks(Runnable r) {
        if (delayed == r) delayed = null;
        if (nextFrame == r) nextFrame = null;
        return true;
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
    void setLayoutParams(ViewGroup.LayoutParams params) { assert params == lp; requestLayout(); }
    ViewTreeObserver getViewTreeObserver() { return tree; }
    WindowInsets getRootWindowInsets() { return insets; }
    View getResources() { return this; }
    View getDisplayMetrics() { return this; }
    void requestLayout() { requested = true; requests++; }
    void invalidate() { }
}
