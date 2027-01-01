package com.deepseekharness.app.ui.contract;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.deepseekharness.app.HarnessService;
import com.deepseekharness.app.LanProxyService;
import com.deepseekharness.app.core.HarnessController;
import com.deepseekharness.app.core.StartupDiagnostics;
import com.deepseekharness.app.ui.QuickChatSheetActivity;
import com.deepseekharness.app.util.Constants;
import com.deepseekharness.app.util.StartupTrace;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * 启动页业务逻辑控制器：负责状态计算、服务启停调度、意图跳转与单一状态派发。
 */
public class LaunchPresenter implements LaunchActions {

    public interface ViewCallback {
        void onRender(LaunchUiState state);
        void onAppendLog(String line);
        void onShowCredentialsDialog();
    }

    private final Context context;
    private final Activity activity;
    private final HarnessController controller;
    private final ViewCallback callback;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable statusRefreshRunnable = this::recalculateState;
    private final HarnessController.StatusListener statusListener = () -> uiHandler.post(statusRefreshRunnable);
    private final StartupDiagnostics.ChangeListener diagnosticsListener = this::requestDiagnosticsRefresh;
    private static final long DIAGNOSTIC_REFRESH_DELAY_MS = 100L;
    private final Object refreshLock = new Object();
    private boolean diagnosticsRefreshPending;
    private final Runnable diagnosticsRefreshRunnable = () -> {
        synchronized (refreshLock) {
            diagnosticsRefreshPending = false;
        }
        recalculateState();
    };

    private volatile boolean isDestroyed = false;
    private volatile boolean active = false;
    private boolean entering;
    private long startAtMs = 0;
    private String customStatusMsg = "";
    private long currentLogRevision = -1;
    private String currentLogText = "";

    private void requestDiagnosticsRefresh() {
        synchronized (refreshLock) {
            if (!active || isDestroyed || diagnosticsRefreshPending) return;
            diagnosticsRefreshPending = true;
            // 首个变化后固定时间刷新；后续变化只合并，不反复推迟，避免连续输出饿死 UI。
            uiHandler.postDelayed(diagnosticsRefreshRunnable, DIAGNOSTIC_REFRESH_DELAY_MS);
        }
    }

    public LaunchPresenter(Activity activity, ViewCallback callback) {
        this.activity = activity;
        this.context = activity.getApplicationContext();
        this.controller = HarnessController.get(context);
        this.callback = callback;
    }

    public void start() {
        if (isDestroyed || active) return;
        active = true;
        controller.addStatusListener(statusListener);
        controller.startupDiagnostics().addChangeListener(diagnosticsListener);
        // 先订阅再取快照，补齐离开页面期间的变化；状态探测只在恢复时主动执行一次。
        recalculateState();
        controller.asyncRefreshStatus();
    }

    public void stop() {
        active = false;
        controller.removeStatusListener(statusListener);
        controller.startupDiagnostics().removeChangeListener(diagnosticsListener);
        uiHandler.removeCallbacks(statusRefreshRunnable);
        synchronized (refreshLock) {
            uiHandler.removeCallbacks(diagnosticsRefreshRunnable);
            diagnosticsRefreshPending = false;
        }
    }

    public void destroy() {
        isDestroyed = true;
        stop();
    }

    public int getSavedPort() {
        return controller.config().getPortInt();
    }

    /** 核心计算：根据核心底层状态生成不可变 UI 状态快照 */
    public void recalculateState() {
        if (isDestroyed || !active) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            uiHandler.post(statusRefreshRunnable);
            return;
        }

        HarnessController.StartupState startup = controller.startupState();
        boolean starting = startup.starting;
        boolean restarting = startup.restarting;
        boolean stopping = startup.stopping;
        boolean running = controller.isWebRunning();
        boolean ready = !starting && !stopping && running && !controller.getWebAuthUrl().isEmpty();

        // 1. 同步最新日志追踪
        StartupTrace.Snapshot trace = startup.trace;
        if (trace.revision != currentLogRevision) {
            currentLogRevision = trace.revision;
            currentLogText = trace.log;
        }

        if (!ready && !starting && !stopping && running) {
            controller.tryRecoverRunningUrl();
        }

        // 2. 状态标题与 Busy 指示 (纯内存感知休眠态，零网络零开销，无应用沙箱权限问题)
        boolean isFrozen = controller.isFrozen();
        String title;
        boolean busy;
        if (stopping) {
            title = "DSH 停止中…";
            busy = true;
        } else if (restarting) {
            title = "DSH 重启中…";
            busy = true;
        } else if (starting) {
            title = "DSH 启动中…";
            busy = true;
        } else if (isFrozen) {
            title = "DSH 休眠中";
            busy = false;
        } else if (ready) {
            title = "DSH 已就绪，可进入";
            busy = false;
        } else if (running) {
            title = "DSH 运行中，正在同步连接…";
            busy = true;
        } else if (!controller.isEnvironmentReady()) {
            title = "⚠️ 未检测到 KernelSU 模块或未授权 Root";
            busy = false;
        } else if (controller.isUserStopped()) {
            title = "DSH 已停止";
            busy = false;
        } else {
            title = "DSH 未运行";
            busy = false;
        }

        // 3. 主操作按钮（启动/进入）状态
        String primaryText;
        boolean primaryEnabled;
        if (stopping || restarting) {
            primaryText = "启动";
            primaryEnabled = false;
        } else if (starting) {
            primaryText = "启动中…";
            primaryEnabled = false;
        } else if (isFrozen || ready || running) {
            primaryText = "进入";
            primaryEnabled = true;
        } else {
            primaryText = "启动";
            primaryEnabled = true;
        }

        // 4. 重启按钮状态
        String restartText = restarting ? "重启中…" : "重启";
        boolean restartEnabled = !starting && !stopping && running && !restarting;

        // 5. 停止按钮状态
        String stopText = stopping ? "停止中…" : "停止";
        boolean stopEnabled = !stopping && (running || starting);

        // 6. 局域网卡片与抽屉入口
        boolean lan = context.getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE)
                .getBoolean(Constants.KEY_LAN_MODE, false);
        boolean lanCardVisible = lan || ready;
        String lanAddress = "";
        boolean sheetBtnVisible = lanCardVisible;

        if (lanCardVisible) {
            if (lan) {
                if (LanProxyService.isBound()) {
                    String ip = HarnessController.getLanAddress();
                    if (ip != null && !ip.isEmpty()) {
                        lanAddress = "🔗 局域网服务已就绪 · " + ip + ":" + LanProxyService.LAN_PORT;
                    } else {
                        lanAddress = "🔗 局域网服务已开启（等待连接 WiFi）";
                    }
                } else if (!LanProxyService.getStartFailure().isEmpty()) {
                    lanAddress = "🔗 " + LanProxyService.getStartFailure();
                } else if (!running) {
                    lanAddress = "🔗 已授权局域网访问 · 请先启动 DSH";
                } else {
                    lanAddress = "🔗 局域网核心代理启动中…";
                }
            } else {
                lanAddress = "🔗 访问地址与鉴权凭据";
            }
        }

        String statusDesc;
        if (!customStatusMsg.isEmpty()) {
            statusDesc = customStatusMsg;
        } else if (isFrozen) {
            statusDesc = "核心已暂停运行以省电，点击「进入」唤醒";
        } else if (ready) {
            statusDesc = "环境完整，核心进程运行正常（端口：" + getSavedPort() + "）";
        } else if (running) {
            statusDesc = "DSH 进程已拉起，正在连接鉴权接口…";
        } else if (stopping) {
            statusDesc = "正在停止后台进程与网络桥接…";
        } else if (starting) {
            statusDesc = "正在拉起 DSH 核心守护进程…";
        } else {
            statusDesc = "点击「启动」开启 DSH 核心服务";
        }

        int issueStepCount = 0;
        for (StartupTrace.StepItem step : trace.steps) {
            if (!step.issues.isEmpty()) {
                issueStepCount += step.issues.size();
            } else if ("fail".equals(step.status)) {
                issueStepCount++;
            }
        }
        boolean startupRunning = startup.isRunning();

        LaunchUiState state = new LaunchUiState(
                title,
                statusDesc,
                busy,
                primaryText,
                primaryEnabled,
                restartText,
                restartEnabled,
                stopText,
                stopEnabled,
                lanCardVisible,
                lanAddress,
                sheetBtnVisible,
                currentLogText,
                currentLogRevision,
                trace.steps,
                trace.elapsedMs,
                trace.generation,
                startupRunning,
                issueStepCount
        );

        if (startup.generation != controller.getWebGeneration()) {
            uiHandler.post(statusRefreshRunnable);
            return;
        }
        // 已在主线程，不再排队一份可能跨代过期的状态。
        if (!isDestroyed && active) callback.onRender(state);
    }

    @Override
    public void onPrimaryActionClick() {
        if (entering || controller.isStarting() || controller.isStopping()) return;
        boolean isFrozen = controller.isFrozen();
        boolean running = controller.isWebRunning();
        boolean hasUrl = !controller.getWebAuthUrl().isEmpty();
        if ((isFrozen || running || hasUrl) && controller.shouldCheckWake()) {
            entering = true;
            long generation = controller.getWebGeneration();
            controller.resumeIfFrozen("启动页主按钮点击", result -> {
                entering = false;
                if (generation != controller.getWebGeneration()) return;
                if (isDestroyed || activity.isFinishing() || activity.isDestroyed()) return;
                if (result == HarnessController.WakeResult.OK) {
                    openExternalBrowser();
                } else if (result == HarnessController.WakeResult.NO_RECEIPT && hasUrl) {
                    com.deepseekharness.app.util.ToastHelper.show(context, "模块未返回唤醒回执，尝试按原方式连接");
                    openExternalBrowser();
                } else if (result == HarnessController.WakeResult.STOPPED) {
                    if (!isFrozen && !running && !controller.isUserStopped()) doStart();
                    else recalculateState();
                } else {
                    com.deepseekharness.app.util.ToastHelper.show(context, "未确认唤醒，请检查模块版本或 Root 授权");
                }
            });
            return;
        }

        if (running && hasUrl) {
            openExternalBrowser();
            return;
        }
        if (running && !hasUrl) {
            com.deepseekharness.app.util.ToastHelper.show(context, "正在同步鉴权凭据，请稍候…");
            controller.tryRecoverRunningUrl();
            return;
        }
        doStart();
    }

    private void doStart() {
        if (controller.isStarting() || controller.isStopping()) return;
        startAtMs = System.currentTimeMillis();
        String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        customStatusMsg = "启动中…（" + time + "）";
        callback.onAppendLog("—— 启动 " + time + " ——");
        recalculateState();

        Consumer<String> startStatus = msg -> {
            long generation = controller.getWebGeneration();
            activity.runOnUiThread(() -> {
                if (isDestroyed || generation != controller.getWebGeneration()) return;
                customStatusMsg = msg;
                if (!controller.getWebAuthUrl().isEmpty()) {
                    long sec = (System.currentTimeMillis() - startAtMs) / 1000;
                    callback.onAppendLog("启动成功，耗时 " + sec + "s");
                    callback.onAppendLog("本机打开：" + controller.getWebAuthUrl()
                            + "　（仅本机；其它设备请用「局域网地址」那条）");
                    if (com.deepseekharness.app.HarnessService.currentInstance != null) {
                        com.deepseekharness.app.HarnessService.currentInstance.refreshNotification();
                    }
                }
                recalculateState();
            });
        };

        boolean accepted = controller.startWeb(startStatus);
        recalculateState();
        if (accepted) {
            com.deepseekharness.app.HarnessService.checkAndSyncService(context);
        }
    }

    @Override
    public void onRestartClick() {
        startAtMs = System.currentTimeMillis();
        String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        customStatusMsg = "重启中…（" + time + "）";
        callback.onAppendLog("—— 强制重启 " + time + " ——");
        recalculateState();

        Consumer<String> startStatus = msg -> {
            long generation = controller.getWebGeneration();
            activity.runOnUiThread(() -> {
                if (isDestroyed || generation != controller.getWebGeneration()) return;
                customStatusMsg = msg;
                if (!controller.getWebAuthUrl().isEmpty()) {
                    long sec = (System.currentTimeMillis() - startAtMs) / 1000;
                    callback.onAppendLog("启动成功，耗时 " + sec + "s");
                    callback.onAppendLog("本机打开：" + controller.getWebAuthUrl()
                            + "　（仅本机；其它设备请用「局域网地址」那条）");
                    if (com.deepseekharness.app.HarnessService.currentInstance != null) {
                        com.deepseekharness.app.HarnessService.currentInstance.refreshNotification();
                    }
                }
                recalculateState();
            });
        };
        controller.restartWeb(startStatus);
        recalculateState();
    }

    @Override
    public void onStopClick() {
        customStatusMsg = "停止中…";
        recalculateState();
        controller.stopWeb(msg -> {
            long generation = controller.getWebGeneration();
            activity.runOnUiThread(() -> {
                if (isDestroyed || generation != controller.getWebGeneration()) return;
                customStatusMsg = msg;
                recalculateState();
                com.deepseekharness.app.HarnessService.stopServiceIfNecessary(context);
            });
        });
        com.deepseekharness.app.HarnessService.stopServiceIfNecessary(context);
    }

    @Override
    public void onOpenSheetClick() {
        try {
            Intent intent = QuickChatSheetActivity.createLaunchIntent(context);
            activity.startActivity(intent);
        } catch (Throwable t) {
            com.deepseekharness.app.util.ToastHelper.show(context, "无法打开快捷对话抽屉：" + t.getMessage());
        }
    }

    @Override
    public void onPortSelect(int port) {
        controller.config().setPort(String.valueOf(port));
    }

    @Override
    public void onPortInput(String port) {
        String p = port.trim();
        if (!p.isEmpty()) {
            controller.config().setPort(p);
        }
    }

    @Override
    public void onLanAddressClick() {
        callback.onShowCredentialsDialog();
    }

    private void openExternalBrowser() {
        String url = controller.getWebAuthUrl();
        if (url.isEmpty()) {
            customStatusMsg = "先点「启动」，等鉴权链接就绪后再进入";
            recalculateState();
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            activity.startActivity(intent);
        } catch (Throwable t) {
            com.deepseekharness.app.util.ToastHelper.show(context, "无法打开浏览器：" + t.getMessage());
        }
    }
}
