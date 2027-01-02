package com.deepseekharness.app.ui.contract;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import com.deepseekharness.app.HttpShellService;
import com.deepseekharness.app.core.ConfigStore;
import com.deepseekharness.app.core.ExactAlarmPermission;
import com.deepseekharness.app.core.ExactAlarmPolicy;
import com.deepseekharness.app.core.GuardSettings;
import com.deepseekharness.app.core.FreezeLogRepository;
import com.deepseekharness.app.core.FreezeLogTimeline;
import com.deepseekharness.app.core.FreezeWhitelistRepository;
import com.deepseekharness.app.core.HarnessController;
import com.deepseekharness.app.ui.dialog.OverlayStyleDialog;
import com.deepseekharness.app.util.Constants;

public class ConfigPresenter implements ConfigActions {

    public interface ViewCallback {
        void onRender(ConfigUiState state);
        void onGoBack();
        void onRequestLocationPermission();
        void onFreezeTestBusy(boolean busy);
        void onFreezeLogBusy(boolean busy);
        void onShowFreezeLog(FreezeLogTimeline log);
        void onFreezeLogDeleted();
        void onOpenFreezeLocation(String path);
        default void onOpenFreezeLocation(String path, boolean exists) { onOpenFreezeLocation(path); }
        void onFreezeWhitelistBusy(boolean busy);
        default void onExactAlarmBusy(boolean busy) { }
    }

    private final Activity activity;
    private final Context context;
    private final ViewCallback callback;
    private final ConfigStore config;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // 重建页面后的读取排在上一个页面提交的写入之后，磁盘同步不阻塞 UI。
    private static final java.util.concurrent.Executor ROOT_MODE_IO =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "dsha-root-mode"));
    private Boolean restrictedRoot;
    private boolean rootModeBusy = true;
    private String currentRootStatus = "正在检测 Root 权限…";
    private volatile boolean realRootIsolated = true;
    private volatile boolean realHostPenetrated = false;
    private volatile boolean hasScannedRealMount = false;
    private volatile String storageState = "BASE";
    private volatile boolean storageMounted = false;
    private volatile int storageRemainingSec = 0;
    private volatile String storageReason = "";
    private volatile boolean hasScannedStorage = false;
    private volatile boolean storageBusy = false;
    private boolean freezeLogBusy = false;
    private boolean freezeTestBusy = false;
    private boolean freezeWhitelistBusy = false;
    private boolean exactAlarmBusy = false;
    private volatile boolean disposed = false;
    private final Runnable storagePollTask = () -> {
        if (!disposed) scanRealStorageStatus();
    };

    public void dispose() {
        disposed = true;
        mainHandler.removeCallbacks(storagePollTask);
    }

    public ConfigPresenter(Activity activity, ViewCallback callback) {
        this.activity = activity;
        this.context = activity.getApplicationContext();
        this.callback = callback;
        this.config = HarnessController.get(context).config();
    }

    public void init() {
        GuardSettings.sync(context, config);
        updateRootMode(null);
        refreshRootStatus();
        scanRealBlockGuardStatus();
        scanRealStorageStatus();
        refreshState();
    }

    public void refreshStorageStatus() {
        scanRealStorageStatus();
    }

    private void refreshRootStatus() {
        new Thread(() -> {
            boolean ok = false;
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
                ok = (p.waitFor() == 0);
            } catch (Throwable ignored) {}
            currentRootStatus = ok
                    ? "Root 授权正常"
                    : "未获取到 Root 权限，请在授权管理器中允许";
            mainHandler.post(this::refreshState);
        }, "check-root-config").start();
    }

    public void refreshState() {
        if (disposed) return;
        SharedPreferences sp = context.getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE);

        String port = config.getPort();
        String taskset = config.getTaskset();
        boolean confirmShell = config.isConfirmShell();
        boolean storageGlobalMount = config.isStorageGlobalMount();
        boolean isIdleFreeze = config.isIdleFreezeEnabled();
        boolean overlayStream = sp.getBoolean("overlay_stream", false);
        boolean capSensors = sp.getBoolean("cap_sensors", false);
        boolean capLocation = sp.getBoolean("cap_location", false);
        boolean isBlockGuardActive = hasScannedRealMount ? realRootIsolated : checkBlockGuardActive();
        boolean isBlockGuardGlobal = hasScannedRealMount ? realHostPenetrated : config.isBlockGuardGlobal();

        boolean allFilesGranted;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            allFilesGranted = Environment.isExternalStorageManager();
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            allFilesGranted = context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        } else {
            allFilesGranted = true;
        }
        String allFilesStatus = allFilesGranted
                ? "已开启：容器可读写手机存储任意文件（含工作区直通）"
                : "未开启：仅能访问 App 私有目录；点击跳转系统设置开启";

        String a11yStatus = checkA11yStatus();

        int freezeCode = HarnessController.get(context).getFreezeState();
        String freezeStatusText;
        if (freezeCode == 1) {
            freezeStatusText = "DSH 处于休眠冻结中 (SIGSTOP 挂起)";
        } else if (freezeCode == 0) {
            freezeStatusText = "DSH 正常运行中";
        } else {
            freezeStatusText = "DSH 核心未启动";
        }

        String blockGuardStatusText;
        if (!hasScannedRealMount) {
            blockGuardStatusText = "隔离模块:检测中…  全局穿透:检测中…";
        } else {
            blockGuardStatusText = "隔离模块:" + (realRootIsolated ? "开" : "关")
                    + "  全局穿透:" + (realHostPenetrated ? "开" : "关");
        }

        String storageStatusText = buildStorageStatusText(storageGlobalMount);
        boolean showStorageReleaseButton = !storageGlobalMount
                && ("TEMPORARY".equals(storageState) || "RELEASING".equals(storageState));
        boolean exactAlarmGranted = ExactAlarmPermission.isGranted(context);
        String exactAlarmStatusText = ExactAlarmPolicy.statusSummary(exactAlarmGranted);

        ConfigUiState state = new ConfigUiState(
                port, taskset, confirmShell, restrictedRoot, rootModeBusy,
                storageGlobalMount, storageStatusText, showStorageReleaseButton, storageBusy,
                isIdleFreeze, overlayStream, capSensors,
                capLocation,
                isBlockGuardActive, isBlockGuardGlobal,
                blockGuardStatusText,
                allFilesStatus, a11yStatus, currentRootStatus,
                freezeCode, freezeStatusText,
                exactAlarmGranted, exactAlarmStatusText
        );
        mainHandler.post(() -> {
            if (!disposed && !activity.isFinishing() && !activity.isDestroyed()) callback.onRender(state);
        });
    }

    @Override
    public void onCheckRootClick() {
        new Thread(() -> {
            boolean ok = false;
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
                ok = (p.waitFor() == 0);
            } catch (Throwable ignored) {}
            final boolean rootOk = ok;
            mainHandler.post(() -> {
                toast(rootOk ? "Root 授权正常" : "未获取到 Root 权限，请在授权管理器中允许");
                refreshRootStatus();
            });
        }, "recheck-root-config").start();
    }

    @Override
    public void onSaveTaskset(String taskset) {
        String cleanTaskset = taskset != null ? taskset.trim().replaceAll("[^0-9,-]", "") : "";
        config.setTaskset(cleanTaskset);
        applyTasksetImmediately(cleanTaskset);
        toast("CPU 核心调度已保存" + (cleanTaskset.isEmpty() ? "（全核调度）" : "：" + cleanTaskset));
        refreshState();
    }

    @Override
    public void onToggleRestrictedRoot(boolean enabled) {
        if (disposed || rootModeBusy || (!enabled && restrictedRoot == null)) return;
        updateRootMode(enabled);
        refreshState();
    }

    private void updateRootMode(Boolean requested) {
        rootModeBusy = true;
        ROOT_MODE_IO.execute(() -> {
            boolean written = false;
            if (requested != null) {
                try {
                    config.setRestrictedRoot(requested);
                    written = true;
                } catch (java.io.IOException | RuntimeException ignored) { /* 读回真实值 */ }
            }
            Boolean actual = null;
            try {
                actual = config.isRestrictedRoot();
            } catch (RuntimeException ignored) { /* 显示修复入口，不将读取异常当成关闭 */ }
            Boolean saved = actual;
            boolean success = written && requested.equals(saved);
            mainHandler.post(() -> {
                if (disposed) return;
                restrictedRoot = saved;
                rootModeBusy = false;
                if (requested != null) {
                    toast(success ? "已保存（重启不重置），下次启动 DSH 生效" : "未能保存或核实完整 Root 设置，请检查应用私有存储");
                }
                refreshState();
            });
        });
    }

    @Override
    public void onToggleConfirmShell(boolean enabled) {
        GuardSettings.setEnabled(context, config, enabled, success -> mainHandler.post(() -> {
            // 快速连续切换只提示最终值；旧任务不能显示与当前开关相反的成功提示。
            if (config.isConfirmShell() != enabled) return;
            toast(success
                    ? (enabled ? "已开启危险命令拦截确认" : "已关闭危险命令拦截确认")
                    : "危险命令确认设置已保存，同步失败，请检查 Root 权限后重试");
        }));
        refreshState();
    }

    @Override
    public void onToggleStorageGlobalMount(boolean enabled) {
        if (storageBusy) return;
        storageBusy = true;
        config.setStorageGlobalMount(enabled);
        refreshState();
        new Thread(() -> {
            if (!enabled) {
                HttpShellService.revokeStorageConversationGrants();
            }
            String out = HttpShellService.runStorageGuard(enabled ? "global-on" : "global-off");
            parseStorageGuardOutput(out);
            storageBusy = false;
            mainHandler.post(() -> {
                if (disposed) return;
                if ("ERROR".equals(storageState)) {
                    toast("共享存储状态同步异常：" + (storageReason.isEmpty() ? "请检查 Root 权限" : storageReason));
                } else if (enabled) {
                    toast(storageMounted
                            ? "已开启全局挂载共享存储（/mnt/手机存储）"
                            : "已开启全局挂载（容器下次启动时生效）");
                } else if ("RELEASING".equals(storageState)) {
                    toast("已关闭全局挂载并撤销本对话授权；目录暂被占用，将每 30 秒自动重试解挂");
                } else {
                    toast("已关闭全局挂载并撤销本对话免确认授权");
                }
                refreshState();
            });
        }, "toggle-storage-global").start();
    }

    @Override
    public void onReleaseStorageTempMount() {
        if (storageBusy) return;
        storageBusy = true;
        refreshState();
        new Thread(() -> {
            String out = HttpShellService.runStorageGuard("release");
            parseStorageGuardOutput(out);
            storageBusy = false;
            mainHandler.post(() -> {
                if (disposed) return;
                if ("BASE".equals(storageState)) {
                    toast("已立即解除共享存储临时挂载");
                } else if ("RELEASING".equals(storageState)) {
                    toast("目录暂被占用，已进入等待解挂并将每 30 秒自动重试");
                } else if ("GLOBAL".equals(storageState)) {
                    toast("当前处于全局挂载模式，如需解除请先关闭上方全局开关");
                } else {
                    toast("解挂状态更新：" + storageState);
                }
                refreshState();
            });
        }, "release-storage-temp").start();
    }

    private void scanRealStorageStatus() {
        new Thread(() -> {
            String out = HttpShellService.runStorageGuard("status");
            parseStorageGuardOutput(out);
            mainHandler.post(this::refreshState);
        }, "scan-storage-status").start();
    }

    private void parseStorageGuardOutput(String out) {
        String st = "BASE";
        boolean mounted = false;
        int rem = 0;
        String reason = "";
        if (out != null && !out.isEmpty()) {
            for (String rawLine : out.split("\n")) {
                String line = rawLine.trim();
                if (line.startsWith("STATE=")) {
                    st = line.substring("STATE=".length()).trim();
                } else if (line.startsWith("MOUNTED=")) {
                    mounted = "1".equals(line.substring("MOUNTED=".length()).trim());
                } else if (line.startsWith("REMAINING_SEC=")) {
                    try {
                        rem = Integer.parseInt(line.substring("REMAINING_SEC=".length()).trim());
                    } catch (NumberFormatException ignored) {}
                } else if (line.startsWith("REASON=")) {
                    reason = line.substring("REASON=".length()).trim();
                }
            }
        }
        storageState = st;
        storageMounted = mounted;
        storageRemainingSec = Math.max(0, rem);
        storageReason = reason;
        hasScannedStorage = true;
        mainHandler.removeCallbacks(storagePollTask);
        if (!disposed && ("TEMPORARY".equals(st) || "RELEASING".equals(st))) {
            mainHandler.postDelayed(storagePollTask, 5000L);
        }
    }

    private String buildStorageStatusText(boolean storageGlobalMount) {
        if (storageBusy) {
            return "正在更新共享存储挂载状态…";
        }
        if (!hasScannedStorage) {
            return storageGlobalMount
                    ? "全局挂载已开启，正在检测挂载状态…"
                    : "基础模式：仅挂载 /sdcard/Download/DSHA，正在检测状态…";
        }
        if ("ERROR".equals(storageState)) {
            return "挂载异常" + (storageReason.isEmpty() ? "" : "（" + storageReason + "）");
        }
        if ("GLOBAL".equals(storageState) || storageGlobalMount) {
            return storageMounted
                    ? "全局挂载中：完整手机存储已挂载至 /mnt/手机存储"
                    : "全局挂载已开启（待容器启动后自动挂载）";
        }
        if ("TEMPORARY".equals(storageState)) {
            return "临时挂载中（/mnt/手机存储），剩余 " + formatRemainingSeconds(storageRemainingSec);
        }
        if ("RELEASING".equals(storageState)) {
            return "等待解挂中（目录被占用，每 30 秒自动重试）";
        }
        return "基础模式：仅挂载 /sdcard/Download/DSHA，完整存储按需申请（10分钟）";
    }

    private static String formatRemainingSeconds(int totalSec) {
        int sec = Math.max(0, totalSec);
        int min = sec / 60;
        int rem = sec % 60;
        if (min > 0) {
            return min + "分" + (rem < 10 ? "0" : "") + rem + "秒";
        }
        return rem + "秒";
    }

    @Override
    public void onToggleIdleFreeze(boolean enabled) {
        HarnessController.get(context).applyIdleFreeze(enabled);
        boolean exact = enabled && ExactAlarmPermission.isGranted(context);
        if (!enabled) toast("已关闭休眠模式");
        else if (!exact) toast("已开启休眠。未获“闹钟和提醒”权限时，有自动化计划就保持运行");
        else toast("已开启休眠模式，息屏闲置 5 分钟、亮屏闲置 30 分钟后检查");
        refreshState();
    }

    @Override
    public void onToggleSensors(boolean enabled) {
        context.getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("cap_sensors", enabled).apply();
        toast(enabled ? "已允许读取传感器与手电" : "已禁用传感器与手电直通");
        refreshState();
    }

    @Override
    public void onToggleLocation(boolean enabled) {
        context.getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("cap_location", enabled).apply();
        if (enabled && context.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            callback.onRequestLocationPermission();
        }
        toast(enabled ? "已允许读取位置" : "已禁用位置直通");
        refreshState();
    }

    @Override public void onBack() { callback.onGoBack(); }
    @Override public void onOpenA11ySettings() { openA11ySettings(); }
    @Override public void onOpenAllFilesSettings() { openAllFilesAccess(); }

    private void execRootMm(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-mm", "-c", cmd});
            p.waitFor();
        } catch (Throwable e) {
            try {
                Process p2 = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
                p2.waitFor();
            } catch (Throwable ignored) {
            }
        }
    }

    private void scanRealBlockGuardStatus() {
        new Thread(() -> {
            boolean rootM = false;
            boolean hostM = false;
            try {
                Process p;
                try {
                    p = Runtime.getRuntime().exec(new String[]{"su", "-mm", "-c", "sh /data/adb/dsha/scripts/block-guard.sh status"});
                } catch (Throwable t) {
                    p = Runtime.getRuntime().exec(new String[]{"su", "-c", "sh /data/adb/dsha/scripts/block-guard.sh status"});
                }
                java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.contains("ROOT:") && line.contains("HOST:")) {
                        rootM = line.contains("ROOT:1");
                        hostM = line.contains("HOST:1");
                        break;
                    }
                }
                p.waitFor();
            } catch (Throwable ignored) {
            }
            realRootIsolated = rootM;
            realHostPenetrated = hostM;
            hasScannedRealMount = true;
            mainHandler.post(this::refreshState);
        }, "scan-block-guard-real").start();
    }

    private boolean checkBlockGuardActive() {
        try {
            java.io.File disabledFlag = new java.io.File(context.getFilesDir(), ".block_guard_disabled");
            if (disabledFlag.exists()) {
                return false;
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    @Override
    public void onToggleBlockGuardActive(boolean enabled) {
        new Thread(() -> {
            try {
                java.io.File disabledFlag = new java.io.File(context.getFilesDir(), ".block_guard_disabled");
                if (enabled) {
                    if (disabledFlag.exists()) disabledFlag.delete();
                } else {
                    if (!disabledFlag.exists()) disabledFlag.createNewFile();
                }

                String cmd = "sh /data/adb/dsha/scripts/block-guard.sh " + (enabled ? "on" : "off");
                execRootMm(cmd);
            } catch (Throwable e) {
                android.util.Log.w("DSHA", "切换物理块设备隔离状态失败: " + e.getMessage());
            }
            scanRealBlockGuardStatus();
            mainHandler.post(() -> {
                toast(enabled ? "已开启底层分区隔离 (保护中)" : "已临时关闭底层分区隔离 (放行底层访问，重启后失效)");
                refreshState();
            });
        }, "toggle-block-guard-active").start();
    }

    @Override
    public void onToggleBlockGuardGlobal(boolean enabled) {
        config.setBlockGuardGlobal(enabled);
        new Thread(() -> {
            try {
                String cmd = "sh /data/adb/dsha/scripts/block-guard.sh " + (enabled ? "global-on" : "global-off");
                execRootMm(cmd);
            } catch (Throwable e) {
                android.util.Log.w("DSHA", "更新全局穿透隔离状态失败: " + e.getMessage());
            }
            scanRealBlockGuardStatus();
            mainHandler.post(() -> {
                toast(enabled ? "已即时开启全局穿透隔离（整机生效）" : "已即时关闭全局穿透隔离（释放宿主）");
                refreshState();
            });
        }, "toggle-block-guard-global").start();
    }

    private void applyTasksetImmediately(String cpus) {
        new Thread(() -> {
            try {
                String cleanCpus = cpus != null ? cpus.trim().replaceAll("[^0-9,-]", "") : "";
                String writeCmd = "mkdir -p /data/adb/dsha/run /data/adb/dsha/rootfs/root/.dsh 2>/dev/null; "
                        + "echo '" + cleanCpus + "' > /data/adb/dsha/run/taskset 2>/dev/null; "
                        + "echo '" + cleanCpus + "' > /data/adb/dsha/rootfs/root/.dsh/taskset 2>/dev/null; ";
                String applyCmd = "PID=$(cat /data/adb/dsha/run/dsh.pid 2>/dev/null); "
                        + "if [ -n \"$PID\" ] && kill -0 \"$PID\" 2>/dev/null; then "
                        + "  if [ -f /dev/cpuset/cgroup.procs ]; then echo \"$PID\" > /dev/cpuset/cgroup.procs 2>/dev/null || true; fi; "
                        + "  TOTAL_CPUS=$(cat /sys/devices/system/cpu/online 2>/dev/null || echo '0-7'); "
                        + "  TARGET_CPUS=\"" + (cleanCpus.isEmpty() ? "$TOTAL_CPUS" : cleanCpus) + "\"; "
                        + "  chroot /data/adb/dsha/rootfs /usr/bin/taskset -a -p -c \"$TARGET_CPUS\" \"$PID\" >/dev/null 2>&1 || true; "
                        + "fi";
                Runtime.getRuntime().exec(new String[]{"su", "-mm", "-c", writeCmd + applyCmd}).waitFor();
            } catch (Throwable e) {
                android.util.Log.w("DSHA", "动态应用 CPU 亲和度异常: " + e.getMessage());
            }
        }, "apply-taskset").start();
    }

    private String checkA11yStatus() {
        try {
            String enabled = Settings.Secure.getString(context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) enabled = "";
            String myService = context.getPackageName() + "/com.deepseekharness.app.DshaAccessibilityService";
            if (enabled.contains(myService)) {
                return "正常：无障碍服务已开启，具备读屏/点按/输入能力";
            } else {
                return "未开启：点此前往系统设置开启无障碍，否则 Agent 无法操作屏幕";
            }
        } catch (Throwable t) {
            return "状态检测失败：" + t.getMessage();
        }
    }

    private void openAllFilesAccess() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + context.getPackageName()));
                activity.startActivity(i);
            } else {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + context.getPackageName()));
                activity.startActivity(i);
            }
        } catch (Throwable t) {
            toast("无法打开设置：" + t.getMessage());
        }
    }

    private void openA11ySettings() {
        try {
            activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Throwable t) {
            toast("无法打开无障碍设置");
        }
    }

    @Override
    public void onTestFreeze() {
        if (disposed || freezeTestBusy) return;
        HarnessController ctrl = HarnessController.get(context);
        // 主页的状态缓存可能尚未刷新，手动测试由脚本在锁内核实真实进程。
        freezeTestBusy = true;
        callback.onFreezeTestBusy(true);
        ctrl.testFreeze(success -> {
            freezeTestBusy = false;
            if (disposed) return;
            callback.onFreezeTestBusy(false);
            if (success) {
                toast("已确认核心冻结");
            } else {
                toast("未确认核心冻结，请查看冻结日志");
            }
            refreshState();
        });
    }

    @Override
    public void onTestWake() {
        if (disposed || freezeTestBusy) return;
        HarnessController ctrl = HarnessController.get(context);
        freezeTestBusy = true;
        callback.onFreezeTestBusy(true);
        ctrl.testWake(success -> {
            freezeTestBusy = false;
            if (disposed) return;
            callback.onFreezeTestBusy(false);
            if (success) {
                toast("已解除休眠，主进程已复苏运行");
            } else {
                toast("未确认解冻接管，请查看冻结日志");
            }
            refreshState();
        });
    }

    @Override
    public void onViewFreezeLog() {
        accessFreezeLog(0);
    }

    @Override
    public void onDeleteFreezeLog() {
        accessFreezeLog(1);
    }

    @Override
    public void onOpenFreezeLogLocation() {
        accessFreezeLog(2);
    }

    private void accessFreezeLog(int operation) {
        if (disposed || freezeLogBusy) return;
        freezeLogBusy = true;
        callback.onFreezeLogBusy(true);
        new Thread(() -> {
            FreezeLogRepository.LocationInfo location = null;
            FreezeLogTimeline log = null;
            String error = null;
            try {
                if (operation == 1) FreezeLogRepository.delete(context.getCacheDir());
                else if (operation == 2) {
                    location = FreezeLogRepository.locationInfo(context.getCacheDir());
                }
                else log = new FreezeLogTimeline(FreezeLogRepository.read(context.getCacheDir()));
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                error = failure.getMessage() != null ? failure.getMessage() : "请检查 Root 权限";
            }
            final FreezeLogRepository.LocationInfo result = location;
            final FreezeLogTimeline timeline = log;
            final String failure = error;
            mainHandler.post(() -> {
                freezeLogBusy = false;
                if (disposed || activity.isFinishing() || activity.isDestroyed()) return;
                callback.onFreezeLogBusy(false);
                if (failure != null) {
                    toast("冻结日志操作失败：" + failure);
                } else if (operation == 1) {
                    callback.onFreezeLogDeleted();
                    toast("日志已删除，后续检查会重新生成");
                } else if (operation == 2) {
                    if (result != null) callback.onOpenFreezeLocation(result.path, result.exists);
                } else callback.onShowFreezeLog(timeline);
            });
        }, "freeze-log-operation").start();
    }

    @Override
    public void onOpenFreezeWhitelistLocation() {
        if (disposed || freezeWhitelistBusy) return;
        freezeWhitelistBusy = true;
        callback.onFreezeWhitelistBusy(true);
        new Thread(() -> {
            String path = null;
            String error = null;
            try {
                path = FreezeWhitelistRepository.prepareLocation(context.getCacheDir());
                if (!disposed && com.deepseekharness.app.util.RootFileLocation.openWithRoot(context.getCacheDir(), path)) path = null;
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                error = failure.getMessage() != null ? failure.getMessage() : "请检查 Root 权限";
            }
            final String result = path;
            final String failure = error;
            mainHandler.post(() -> {
                freezeWhitelistBusy = false;
                if (disposed || activity.isFinishing() || activity.isDestroyed()) return;
                callback.onFreezeWhitelistBusy(false);
                if (failure != null) toast("打开黑名单位置失败：" + failure);
                else if (result != null) callback.onOpenFreezeLocation(result);
            });
        }, "open-freeze-whitelist").start();
    }

    @Override
    public void onOpenExactAlarmSettings() {
        if (disposed) return;
        ExactAlarmPermission.OpenResult result = ExactAlarmPermission.openSettings(activity);
        String hint = ExactAlarmPermission.openSettingsHint(result);
        if (!hint.isEmpty()) toastLong(hint);
    }

    @Override
    public void onGrantExactAlarmWithRoot() {
        if (disposed || exactAlarmBusy) return;
        exactAlarmBusy = true;
        callback.onExactAlarmBusy(true);
        new Thread(() -> {
            ExactAlarmPermission.GrantResult result = ExactAlarmPermission.grantWithRoot(context);
            mainHandler.post(() -> {
                exactAlarmBusy = false;
                if (disposed || activity.isFinishing() || activity.isDestroyed()) return;
                callback.onExactAlarmBusy(false);
                toastLong(result.message);
                refreshState();
            });
        }, "grant-exact-alarm-root").start();
    }

    private void toast(String msg) {
        com.deepseekharness.app.util.ToastHelper.show(context, msg);
    }

    private void toastLong(String msg) {
        com.deepseekharness.app.util.ToastHelper.show(context, msg, android.widget.Toast.LENGTH_LONG);
    }
}
