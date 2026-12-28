package com.deepseekharness.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.deepseekharness.app.core.ConfigStore;
import com.deepseekharness.app.core.HarnessController;
import com.deepseekharness.app.util.Constants;
import com.deepseekharness.app.util.SensitiveData;

/**
 * 前台保活服务：
 *  - startForeground 常驻通知，防止 Android LMK 回收进程；
 *  - 配合确保 3095 设备能力桥（HttpShellService）已启动，但不托管其关闭（随应用进程常驻）；
 *  - 动态 WakeLock 调度（仅在长任务执行时持锁，任务结束与熄屏自动休眠）；
 *  - 纯粹的前台保活，不设置误杀守护进程的看门狗。
 */
public class HarnessService extends Service {

    public static final String ACTION_START = "com.deepseekharness.app.START";
    public static final String ACTION_STOP = "com.deepseekharness.app.STOP";

    private static final String CHANNEL_ID = "dsh_harness_channel";
    private static final int NOTIF_ID = 1001;

    private HarnessController c;
    public static volatile HarnessService currentInstance;
    private android.content.BroadcastReceiver screenReceiver;
    private static android.content.BroadcastReceiver freezerReceiver;

    /** 动态休眠与任务保活使用的锁。 */
    private android.os.PowerManager.WakeLock wakeLock;
    private long heldTaskDeadline;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private static volatile long sLastTaskActiveTime = 0L;
    private static final long TASK_LOCK_LIMIT_MS = 10 * 60 * 1000L;
    private static final java.util.concurrent.atomic.AtomicLong taskLockDeadline =
            new java.util.concurrent.atomic.AtomicLong();

    /** 同一轮任务的固定预算，重复进度、亮屏、解锁均不重新计时。Wi-Fi 锁也要有上限。 */
    private final android.os.Handler screenOffTimeoutHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable screenOffTimeoutRunnable = this::expireTaskLocks;

    private synchronized void expireTaskLocks() {
        if (taskLockDeadline.get() <= android.os.SystemClock.elapsedRealtime()) releaseLocks();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        currentInstance = this;
        c = HarnessController.get(this);
        createChannel();
        ConfigStore cfg = new ConfigStore(this);
        if (!cfg.isPersistentNotificationEnabled()) {
            stopSelf();
            return;
        }
        try {
            showForegroundNotification();
        } catch (RuntimeException error) {
            android.util.Log.w("DSHA", "前台服务未获系统允许: " + error.getClass().getSimpleName());
            stopSelf();
            return;
        }
        // 确保 3095 桥（Agent 调用设备与运行时能力）已启动；其生命周期独立于本前台服务
        ensureBridgeRunning();
    }

    private void ensureBridgeRunning() {
        try {
            HttpShellService.ensureStarted(this);
        } catch (Throwable e) {
            android.util.Log.w("DSHA", "3090 桥启动异常: " + e.getMessage());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            showForegroundNotification();
        } catch (Throwable e) {
            android.util.Log.w("DSHA", "onStartCommand startForeground 失败: "
                    + SensitiveData.redact(String.valueOf(e)));
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopWebAndSelf();
            return START_NOT_STICKY;
        }

        ensureBridgeRunning();
        watchFreezerScreen(getApplicationContext());
        startScreenWatcher();
        return START_STICKY;
    }

    private void stopWebAndSelf() {
        stopScreenWatcher();
        releaseLocks();
        try {
            c.stopWeb(msg -> { });
        } catch (Throwable ignored) {
        }
        stopForeground(true);
        stopSelf();
    }

    // ================= 动态休眠与按需持锁 =================

    private synchronized void acquireLocks() {
        try {
            if (!isTaskRunning()) {
                // 无后台长任务正在运行：不持锁，允许系统自由深睡
                return;
            }
            long deadline = taskLockDeadline.get();
            long remaining = deadline - android.os.SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                releaseLocks();
                return;
            }
            screenOffTimeoutHandler.removeCallbacks(screenOffTimeoutRunnable);
            screenOffTimeoutHandler.postDelayed(screenOffTimeoutRunnable, remaining);
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && (wakeLock == null || !wakeLock.isHeld() || heldTaskDeadline != deadline)) {
                // 息屏复核回调可能还在路上。新一轮先接管，再放旧锁，避免旧超时释放新任务的锁。
                android.os.PowerManager.WakeLock next = pm.newWakeLock(
                        android.os.PowerManager.PARTIAL_WAKE_LOCK, "DSHA:task");
                next.setReferenceCounted(false);
                next.acquire(remaining); // 单次任务最多持锁 10 分钟防死锁
                android.os.PowerManager.WakeLock previous = wakeLock;
                wakeLock = next;
                heldTaskDeadline = deadline;
                if (previous != null && previous.isHeld()) previous.release();
            }
            // 仅在局域网模式下才需要申请 WifiLock；本机回环 127.0.0.1 绝不占用 Wi-Fi 硬件，彻底消除射频待机耗电
            boolean isLan = new com.deepseekharness.app.core.ConfigStore(this).isLanMode();
            if (isLan && pm != null && pm.isInteractive()) {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                        getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null && (wifiLock == null || !wifiLock.isHeld())) {
                    wifiLock = wm.createWifiLock(
                            android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DSHA:wifi");
                    wifiLock.setReferenceCounted(false);
                    wifiLock.acquire();
                }
            }
        } catch (Throwable t) {
            android.util.Log.w("DSHA", "[保活] 取锁失败: " + SensitiveData.redact(String.valueOf(t)));
        }
    }

    private synchronized void releaseWifiLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {}
        wifiLock = null;
    }

    private synchronized void releaseLocks() {
        try {
            screenOffTimeoutHandler.removeCallbacks(screenOffTimeoutRunnable);
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
        releaseWifiLock();
        wakeLock = null;
        heldTaskDeadline = 0;
    }

    private void startScreenWatcher() {
        if (screenReceiver != null) return;
        try {
            screenReceiver = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null || intent.getAction() == null) return;
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        // 熄屏：无论是否有任务，本机回环均无须占用物理 Wi-Fi 射频芯片，立即放锁让网卡休眠
                        releaseWifiLock();
                        long idleTime = android.os.SystemClock.elapsedRealtime() - sLastTaskActiveTime;
                        // 若无任务在跑，或任务已超过 5 分钟无任何刷新（防假活/丢包死锁），立即释放 WakeLock 进入系统 Deep Sleep
                        if (!isTaskRunning() || idleTime > 5 * 60 * 1000L) {
                            releaseLocks();
                            android.util.Log.i("DSHA", "[保活] 息屏后已释放任务锁");
                        }
                    } else if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                        if (isTaskRunning()) {
                            acquireLocks();
                        }
                    }
                }
            };
            android.content.IntentFilter filter = new android.content.IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(screenReceiver, filter);
        } catch (Throwable e) {
            android.util.Log.w("DSHA", "注册屏幕状态监听失败: " + e.getMessage());
        }
    }

    private void stopScreenWatcher() {
        screenOffTimeoutHandler.removeCallbacks(screenOffTimeoutRunnable);
        if (screenReceiver != null) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (Throwable ignored) {}
            screenReceiver = null;
        }
    }

    // 息屏通知与前台服务的任务锁分开：关闭常驻通知不应关闭已开启的闲置冻结。
    // 只注册到 Application，进程退出后由系统注销。解锁与亮屏均不发送 wake。
    private static synchronized void watchFreezerScreen(Context app) {
        if (freezerReceiver != null) return;
        android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String action = intent == null ? null : intent.getAction();
                boolean on = Intent.ACTION_SCREEN_ON.equals(action);
                if (!on && !Intent.ACTION_SCREEN_OFF.equals(action)) return;
                HarnessController controller = HarnessController.get(app);
                if (!controller.shouldReportScreen()) return;
                PendingResult result = goAsync();
                controller.reportScreen(on, result::finish);
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
            freezerReceiver = receiver;
        } catch (RuntimeException error) {
            android.util.Log.w("DSHA", "屏幕事件注册失败，暂用守护脚本巡检");
        }
    }

    private boolean isTaskRunning() {
        return HttpShellService.isTaskActive;
    }

    public synchronized void checkAndReleaseLocksIfIdle() {
        try {
            if (!isTaskRunning()) {
                releaseLocks();
                android.util.Log.i("DSHA", "[保活] 任务已结束，已释放全部 WakeLock/WifiLock");
            }
        } catch (Throwable ignored) {}
    }

    /** 返回值仅标记忙转闲；超时后即使再次上报同一轮进度，也不重置截止时间。 */
    static boolean updateTaskBudget(boolean running, long now) {
        if (!running) return taskLockDeadline.getAndSet(0) != 0;
        sLastTaskActiveTime = now;
        taskLockDeadline.compareAndSet(0, now + TASK_LOCK_LIMIT_MS);
        return false;
    }

    /** 只由实际停服流程调用，不因通知开关、进程重建或迟到的 UI 广播而中断真实任务。 */
    public static void onCoreStopping() {
        taskLockDeadline.set(0);
        HttpShellService.isTaskActive = false;
        HarnessService service = currentInstance;
        if (service != null) service.releaseLocks();
    }

    public static void onTaskStateChanged(Context ctx, boolean running) {
        HarnessService s = currentInstance;
        // 息屏时首次检查若仍在工作，实际结束后需要重新按剩余时间计时，不能再等一轮巡检。
        // 只在忙转闲时通知一次；传递期间沿用已有任务锁，不创建新锁或增加超时时间。
        boolean handingOff = false;
        if (updateTaskBudget(running, android.os.SystemClock.elapsedRealtime()) && ctx != null) {
            try {
                android.os.PowerManager pm = ctx.getSystemService(android.os.PowerManager.class);
                HarnessController controller = HarnessController.get(ctx);
                if (pm != null && !pm.isInteractive() && controller.shouldReportScreen()) {
                    controller.reportScreen(false, () -> {
                        if (s != null) s.checkAndReleaseLocksIfIdle();
                    });
                    handingOff = true;
                }
            } catch (RuntimeException error) {
                android.util.Log.w("DSHA", "任务结束后的息屏复核通知失败");
            }
        }
        if (s != null) {
            if (running) {
                s.acquireLocks();
            } else if (!handingOff) {
                s.checkAndReleaseLocksIfIdle();
            }
        }
        if (!running && ctx != null) {
            try {
                com.deepseekharness.app.phone.PhoneControl pc =
                        com.deepseekharness.app.phone.PhoneControl.peek();
                if (pc != null) {
                    boolean wasActive = pc.getTasks().isActive();
                    if (pc.finishTask(null) && wasActive
                            && com.deepseekharness.app.phone.a11y.OverlayPrefs.returnToApp(ctx)) {
                        pc.reopen(null, null);
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onDestroy() {
        if (currentInstance == this) currentInstance = null;
        stopScreenWatcher();
        releaseLocks();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void showForegroundNotification() {
        ConfigStore cfg = new ConfigStore(this);
        if (!cfg.isPersistentNotificationEnabled()) {
            stopForeground(true);
            return;
        }
        boolean isFrozen = (c != null && c.isFrozen()) || new java.io.File("/data/adb/dsha/run/freezer.state").exists();
        String title = isFrozen ? "大肥鱼休眠" : "大肥鱼运行中";
        String text = isFrozen ? "Deepseek Harness已冻结" : "Deepseek Harness核心运行中";
        Notification notification = buildNotification(title, text);
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(NOTIF_ID, notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NOTIF_ID, notification);
    }

    public void refreshNotification() {
        try {
            ConfigStore cfg = new ConfigStore(this);
            if (!cfg.isPersistentNotificationEnabled()) {
                stopForeground(true);
                return;
            }
            boolean isFrozen = (c != null && c.isFrozen()) || new java.io.File("/data/adb/dsha/run/freezer.state").exists();
            String title = isFrozen ? "大肥鱼休眠" : "大肥鱼运行中";
            String text = isFrozen ? "Deepseek Harness已冻结" : "Deepseek Harness核心运行中";
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(title, text));
            }
        } catch (Throwable ignored) {}
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "DSHA后台服务", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("保持 DeepSeek Harness 原生守护与硬件桥后台运行");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String title, String text) {
        return buildNotification(this, title, text, true);
    }

    private Notification buildNotification(String title, String text, boolean ongoing) {
        return buildNotification(this, title, text, ongoing);
    }

    public static Notification buildNotification(Context ctx, String title, String text, boolean ongoing) {
        Intent sheetIntent = new Intent(ctx, com.deepseekharness.app.ui.QuickChatSheetActivity.class)
                .setAction("com.deepseekharness.app.OPEN_SHEET")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        PendingIntent sheetPi = PendingIntent.getActivity(ctx, 1, sheetIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_whale_logo)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(sheetPi)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true);

        try {
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeResource(ctx.getResources(), R.drawable.ic_whale_logo);
            if (bmp != null) b.setLargeIcon(bmp);
        } catch (Throwable ignored) {}

        return b.build();
    }

    public static void updateFreezeState(boolean frozen) {
        updateCoreState(null, frozen ? Constants.CORE_STATE_FROZEN : Constants.CORE_STATE_RUNNING);
    }

    public static void updateFreezeState(Context callerCtx, boolean frozen, boolean dead) {
        if (dead) {
            updateCoreState(callerCtx, Constants.CORE_STATE_ERROR);
        } else {
            updateCoreState(callerCtx, frozen ? Constants.CORE_STATE_FROZEN : Constants.CORE_STATE_RUNNING);
        }
    }

    /**
     * 核心生命周期统一入口（由 Shell 广播或系统内部直接驱动）
     * 运行时: 标题「大肥鱼运行中」，副标题「Deepseek Harness核心运行中」
     * 休眠时: 标题「大肥鱼休眠」，副标题「Deepseek Harness已冻结」
     * 关闭时: 标题「大肥鱼已关闭」，副标题「Deepseek Harness未运行」
     * 异常时: 标题「大肥鱼异常」，副标题「Deepseek Harness未运行」
     */
    public static void updateCoreState(Context callerCtx, int state) {
        Context ctx = callerCtx;
        if (ctx == null && currentInstance != null) {
            ctx = currentInstance;
        }
        if (ctx == null) {
            ctx = com.deepseekharness.app.DshaApp.get();
        }
        if (ctx == null) return;

        try {
            // 通知开关只影响显示。状态提示在 APK 进程重建后仍用于避免被动探活。
            HarnessController.get(ctx).setFrozenState(state == Constants.CORE_STATE_FROZEN);
            ConfigStore cfg = new ConfigStore(ctx);
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);

            // 开关门禁：如果常驻通知开关已关闭，绝不显示任何通知并清除残留
            if (!cfg.isPersistentNotificationEnabled()) {
                if (nm != null) nm.cancel(NOTIF_ID);
                return;
            }

            String title;
            String text;
            boolean ongoing = true;

            switch (state) {
                case Constants.CORE_STATE_RUNNING:
                    title = "大肥鱼运行中";
                    text = "Deepseek Harness核心运行中";
                    ongoing = true;
                    break;
                case Constants.CORE_STATE_FROZEN:
                    title = "大肥鱼休眠";
                    text = "Deepseek Harness已冻结";
                    ongoing = true;
                    break;
                case Constants.CORE_STATE_STOPPED:
                    title = "大肥鱼已关闭";
                    text = "Deepseek Harness未运行";
                    ongoing = false; // 允许用户划掉关闭状态通知
                    if (currentInstance != null) {
                        currentInstance.stopForeground(false);
                    }
                    break;
                case Constants.CORE_STATE_ERROR:
                default:
                    title = "大肥鱼异常";
                    text = "Deepseek Harness未运行";
                    ongoing = false;
                    if (currentInstance != null) {
                        currentInstance.stopForeground(false);
                    }
                    break;
            }

            if (nm != null) {
                Notification notif = buildNotification(ctx, title, text, ongoing);
                nm.notify(NOTIF_ID, notif);
                android.util.Log.i("DSHA", "[常驻通知] 状态已原子切换至: state=" + state + ", title=" + title);
            }
        } catch (Throwable t) {
            android.util.Log.w("DSHA", "[常驻通知] 状态切换异常: " + t.getMessage());
        }
    }

    // ================= 核心运转与常驻通知联动管理 =================

    /**
     * 根据底层核心运转状态与用户常驻通知开关，同步服务与通知状态。
     */
    public static void checkAndSyncService(Context ctx) {
        if (ctx == null) return;
        Context appCtx = ctx.getApplicationContext();
        watchFreezerScreen(appCtx);
        ConfigStore cfg = new ConfigStore(appCtx);
        boolean enabled = cfg.isPersistentNotificationEnabled();
        HarnessController controller = HarnessController.get(appCtx);
        boolean running = controller != null && controller.isWebRunning();

        if (enabled && running) {
            startServiceIfNecessary(appCtx);
        } else if (!enabled || !running) {
            stopServiceIfNecessary(appCtx);
        }
    }

    public static void startServiceIfNecessary(Context ctx) {
        try {
            Intent svc = new Intent(ctx, HarnessService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
        } catch (Throwable t) {
            android.util.Log.w("DSHA", "拉起保活常驻通知服务失败: " + t.getMessage());
        }
    }

    public static void stopServiceIfNecessary(Context ctx) {
        try {
            if (currentInstance != null) {
                currentInstance.stopForeground(true);
                currentInstance.stopSelf();
            } else {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(NOTIF_ID);
            }
        } catch (Throwable ignored) {}
    }
}
