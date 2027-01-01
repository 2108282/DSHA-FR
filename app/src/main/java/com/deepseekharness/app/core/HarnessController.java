package com.deepseekharness.app.core;
import com.deepseekharness.app.util.Compat;

import android.content.Context;
import android.util.Log;

import com.deepseekharness.app.FreezeAlarmReceiver;
import com.deepseekharness.app.runtime.ProotBootstrap;
import com.deepseekharness.app.runtime.WebProcessManager;
import com.deepseekharness.app.util.Constants;
import com.deepseekharness.app.util.DshAuthUrl;
import com.deepseekharness.app.util.Fmt;
import com.deepseekharness.app.util.ShellQuote;
import com.deepseekharness.app.util.StartupTrace;
import com.deepseekharness.app.util.WebLifecycle;
import com.deepseekharness.app.util.WebProcSel;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 业务编排核心：环境准备 + 启动/停止 dsh Web + BrowserAuth 鉴权链接捕获。
 */
public class HarnessController {

    private final Context ctx;
    private final ConfigStore config;
    private final ProotBootstrap proot;
    private final WebProcessManager webProc;
    private final StartupDiagnostics startupDiagnostics;
    private static StartupDiagnostics sharedStartupDiagnostics;
    /** 旧调用方仍会 new Controller，故队列与门控都必须是进程级。 */
    private static final WebLifecycle lifecycle = new WebLifecycle();
    private static final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dsh-io");
        t.setDaemon(true);
        return t;
    });
    private static Future<?> stopTask;
    private static Process activeStartProcess;

    /**
     * 当前 dsh 进程打印的 BrowserAuth 鉴权链接（内存态，不落盘）。
     * 与门控共用进程级生命周期，页面重建不会丢失，旧进程不能覆盖新会话。
     */
    private static volatile String webAuthUrl = "";

    private static final String FREEZER = "sh /data/adb/dsha/scripts/idle-freezer.sh ";
    private static final String IDLE_FLAG = "/data/adb/dsha/run/idle_freeze_enabled";
    private static final String FROZEN_HINT = "freezer_frozen_hint";
    // 仅作显示和禁止主动探活的提示。宿主文件对普通 APK 不一定可读，每次明确进入仍须核验。
    private static boolean hintLoaded;
    private static volatile boolean isFrozen = false;
    private static volatile long nextTouchCheckMs;

    public boolean isFrozen() {
        return isFrozen;
    }

    public void setFrozenState(boolean frozen) {
        synchronized (HarnessController.class) {
            if (isFrozen == frozen) return;
            isFrozen = frozen;
            if (frozen) nextTouchCheckMs = 0;
            ctx.getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE)
                    .edit().putBoolean(FROZEN_HINT, frozen).apply();
        }
        notifyStatusChanged();
    }

    public HarnessController(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.config = new ConfigStore(this.ctx);
        synchronized (HarnessController.class) {
            // 旧入口会 new Controller；诊断与进程级 lifecycle 必须共用同一数据源和通知。
            if (sharedStartupDiagnostics == null) {
                sharedStartupDiagnostics = new StartupDiagnostics(this.ctx);
            }
            this.startupDiagnostics = sharedStartupDiagnostics;
            if (!hintLoaded) {
                isFrozen = this.ctx.getSharedPreferences(Constants.PREFS, Context.MODE_PRIVATE)
                        .getBoolean(FROZEN_HINT, false);
                hintLoaded = true;
            }
        }
        this.proot = new ProotBootstrap(this.ctx);
        this.webProc = new WebProcessManager(proot);
        if ("ksu_chroot".equals(proot.runtime().id())) {
            GuardSettings.initialize(this.ctx, config);
        }
    }

    public StartupDiagnostics startupDiagnostics() {
        return startupDiagnostics;
    }

    /** 生命周期和诊断在同一把锁内取样，禁止用新一轮 running 驱动上一轮步骤。 */
    public static final class StartupState {
        public final long generation;
        public final boolean starting, restarting, stopping;
        public final StartupTrace.Snapshot trace;

        private StartupState(long generation, boolean starting, boolean restarting, boolean stopping,
                             StartupTrace.Snapshot trace) {
            this.generation = generation;
            this.starting = starting;
            this.restarting = restarting;
            this.stopping = stopping;
            this.trace = trace;
        }

        public boolean isRunning() {
            return trace.generation == generation && !trace.finished && (starting || restarting);
        }
    }

    public StartupState startupState() {
        synchronized (lifecycle) {
            return new StartupState(lifecycle.generation(), lifecycle.isStarting(),
                    lifecycle.isRestarting(), lifecycle.isStopping(), startupDiagnostics.snapshot());
        }
    }

    public ConfigStore config() {
        return config;
    }

    public ProotBootstrap proot() {
        return proot;
    }

    /** 历史别名，供设备桥等调用方访问运行时。 */
    public ProotBootstrap getProot() {
        return proot;
    }

    public int getPort() {
        if ("ksu_chroot".equals(proot.runtime().id())) {
            if (webAuthUrl != null && !webAuthUrl.isEmpty()) {
                int extracted = DshAuthUrl.extractPort(webAuthUrl);
                if (extracted > 0) return extracted;
            }
            File portFile = new File("/data/adb/dsha/run/port");
            if (portFile.exists() && portFile.canRead()) {
                try {
                    String p = new String(Compat.readAllBytes(portFile), StandardCharsets.UTF_8).trim();
                    int parsed = Integer.parseInt(p);
                    if (parsed > 0 && parsed <= 65535) return parsed;
                } catch (Throwable ignored) {}
            }
        }
        return config != null ? config.getPortInt() : 3080;
    }

    private static final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private static volatile boolean lastKnownWebRunning = false;
    private static volatile long lastStatusCheckMs = 0L;
    private static volatile long lastRecoverAttemptMs = 0L;

    public interface StatusListener {
        void onStatusChanged();
    }
    private static final java.util.concurrent.CopyOnWriteArrayList<StatusListener> statusListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    public void addStatusListener(StatusListener listener) {
        if (listener != null && !statusListeners.contains(listener)) {
            statusListeners.add(listener);
        }
    }

    public void removeStatusListener(StatusListener listener) {
        if (listener != null) {
            statusListeners.remove(listener);
        }
    }

    private void notifyStatusChanged() {
        if (statusListeners.isEmpty()) return;
        uiHandler.post(() -> {
            for (StatusListener l : statusListeners) {
                try {
                    l.onStatusChanged();
                } catch (Throwable ignored) {}
            }
        });
    }

    /** 异步刷新后台状态：优先使用非 Root 原生 Socket 探活与私有沙盒凭据，零弹窗零干扰。 */
    public void asyncRefreshStatus() {
        if (!"ksu_chroot".equals(proot.runtime().id())) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (isStarting() || isStopping()) return;
        if (now - lastStatusCheckMs < 1200L) return;
        lastStatusCheckMs = now;
        io.execute(() -> {
            boolean running = false;
            boolean frozen = isFrozen;
            String foundUrl = null;

            // 0. 休眠冻结铁律守卫：若内存已标记为休眠态，或底层 freezer.state 存在
            // 严禁主动发起向 3080 端口的 Socket 探活连接，坚决杜绝自己抹杀休眠状态！
            boolean stateFileFrozen = false;
            try {
                java.io.File sf1 = new java.io.File("/data/adb/dsha/run/freezer.state");
                java.io.File sf2 = new java.io.File(ctx.getFilesDir(), "freezer.state");
                stateFileFrozen = (sf1.exists() && sf1.canRead()) || (sf2.exists() && sf2.canRead());
            } catch (Throwable ignored) {}

            if (frozen || stateFileFrozen) {
                if (stateFileFrozen) setFrozenState(true);
                lastKnownWebRunning = true;
                return;
            }

            // 1. 优先读取私有沙盒中的 .auth_url 文件（零 Root）
            try {
                java.io.File privateAuthFile = new java.io.File(ctx.getFilesDir(), ".auth_url");
                if (privateAuthFile.exists() && privateAuthFile.canRead()) {
                    String u = new String(java.nio.file.Files.readAllBytes(privateAuthFile.toPath()), StandardCharsets.UTF_8).trim();
                    if (u.startsWith("http://127.0.0.1:")) {
                        foundUrl = u;
                    }
                }
            } catch (Throwable ignored) {}

            // 2. 原生 Socket 毫秒级极速探活（零 Root）
            int currentPort = getPort();
            boolean socketAlive = false;
            try (java.net.Socket s = new java.net.Socket()) {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", currentPort), 120);
                socketAlive = true;
            } catch (Throwable ignored) {}

            // 处于休眠冻结态，进程被 SIGSTOP 挂起，端口不通属于正常现象。
            running = socketAlive || isFrozen;

            boolean changed = false;
            // Socket 握手仅表示端口可达，不得覆盖在探活期间收到的冻结广播。
            if (lastKnownWebRunning != running) {
                lastKnownWebRunning = running;
                changed = true;
            }

            if (running) {
                if (foundUrl != null && !foundUrl.isEmpty()) {
                    synchronized (lifecycle) {
                        if (webAuthUrl.isEmpty() || !webAuthUrl.equals(foundUrl)) {
                            webAuthUrl = foundUrl;
                            changed = true;
                        }
                    }
                }
            } else {
                synchronized (lifecycle) {
                    if (!webAuthUrl.isEmpty()) {
                        webAuthUrl = "";
                        changed = true;
                    }
                }
            }

            if (changed) {
                notifyStatusChanged();
            }
        });
    }

    /** Web 是否在运行（针对 ksu_chroot 严禁在主线程执行网络 Socket 或 su，子线程毫秒级探活）。 */
    public boolean isWebRunning() {
        // 0. 休眠冻结判定：若处于休眠中，主进程只是被 SIGSTOP 挂起，绝对视为运行态
        if (isFrozen || new java.io.File("/data/adb/dsha/run/freezer.state").exists()) {
            if (!isFrozen) setFrozenState(true);
            return true;
        }

        // 1. 主线程调用：绝不能执行网络或同步 su，返回已知状态并异步触发刷新
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            asyncRefreshStatus();
            return lastKnownWebRunning;
        }

        // 2. 子线程调用：使用 150ms 快速 Socket 探活
        int currentPort = getPort();
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress("127.0.0.1", currentPort), 150);
            if (!lastKnownWebRunning) {
                lastKnownWebRunning = true;
                notifyStatusChanged();
            }
            return true;
        } catch (Throwable ignored) {
        }

        // 连接失败
        if (lastKnownWebRunning) {
            lastKnownWebRunning = false;
            synchronized (lifecycle) {
                webAuthUrl = "";
            }
            notifyStatusChanged();
        }
        return false;
    }

    /** 若服务已在后台运行但内存中鉴权链接丢失，尝试从本地私有沙盒恢复鉴权链接（纯本地读，零 Root 零弹窗）。 */
    public void tryRecoverRunningUrl() {
        if (!webAuthUrl.isEmpty()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastRecoverAttemptMs < 2000L) return;
        lastRecoverAttemptMs = now;
        try {
            java.io.File privateAuthFile = new java.io.File(ctx.getFilesDir(), ".auth_url");
            if (privateAuthFile.exists() && privateAuthFile.canRead()) {
                String u = new String(java.nio.file.Files.readAllBytes(privateAuthFile.toPath()), StandardCharsets.UTF_8).trim();
                if (u.startsWith("http://127.0.0.1:")) {
                    synchronized (lifecycle) {
                        if (webAuthUrl.isEmpty()) {
                            webAuthUrl = u;
                        }
                    }
                    notifyStatusChanged();
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 进程级单例，供设备桥与保活服务共享。 */
    private static volatile HarnessController instance;

    public static HarnessController get(Context ctx) {
        if (instance == null) {
            synchronized (HarnessController.class) {
                if (instance == null) {
                    instance = new HarnessController(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    public static String fmtBytes(long b) {
        return Fmt.bytes(b);
    }

    public void logActivity(String s) {
        Log.i("DSHA", s == null ? "" : s);
    }

    /** 读取 assets 里的脚本全文（供备份/自愈等注入 rootfs）。 */
    public String readAsset(String name) {
        try {
            java.io.InputStream in = ctx.getAssets().open(name);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            in.close();
            // 资产在 Windows 检出时可能是 CRLF，注入容器后脚本认不了 \r → 统一转 LF
            return bos.toString("UTF-8").replace("\r\n", "\n").replace("\r", "\n");
        } catch (Exception e) {
            return "";
        }
    }

    public boolean isEnvironmentReady() {
        return proot.isEnvironmentReady();
    }

    public boolean hasOfflineBundle() {
        return proot.hasOfflineBundle();
    }

    /** 当前 BrowserAuth 鉴权链接；dsh 还没打印出来时尝试同步恢复。 */
    public String getWebAuthUrl() {
        if (webAuthUrl.isEmpty()) {
            recoverRunningUrlSync();
        }
        return webAuthUrl;
    }

    /** 同步恢复运行中的鉴权 URL（优先从私有沙盒安全直投文件获取，零 Root 零弹窗）。 */
    public String recoverRunningUrlSync() {
        if (!webAuthUrl.isEmpty()) return webAuthUrl;
        if ("ksu_chroot".equals(proot.runtime().id())) {
            try {
                java.io.File privateAuthFile = new java.io.File(ctx.getFilesDir(), ".auth_url");
                if (privateAuthFile.exists() && privateAuthFile.canRead()) {
                    String u = new String(java.nio.file.Files.readAllBytes(privateAuthFile.toPath()), StandardCharsets.UTF_8).trim();
                    if (u.startsWith("http://127.0.0.1:")) {
                        synchronized (lifecycle) {
                            webAuthUrl = u;
                        }
                        return webAuthUrl;
                    }
                }
                java.io.File privateTokenFile = new java.io.File(ctx.getFilesDir(), ".launch_token");
                if (privateTokenFile.exists() && privateTokenFile.canRead()) {
                    String token = new String(java.nio.file.Files.readAllBytes(privateTokenFile.toPath()), StandardCharsets.UTF_8).trim();
                    if (!token.isEmpty() && token.length() >= 20) {
                        String u = "http://127.0.0.1:" + getPort() + "/?token=" + token;
                        synchronized (lifecycle) {
                            webAuthUrl = u;
                        }
                        return webAuthUrl;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return webAuthUrl;
    }

    /** 清空内存中缓存的鉴权 URL，供强制刷新/自愈时重新从后端获取。 */
    public void clearWebAuthUrl() {
        synchronized (lifecycle) {
            webAuthUrl = "";
        }
        lastRecoverAttemptMs = 0L;
    }

    /** 更新鉴权 URL。 */
    public void updateWebAuthUrl(String url) {
        if (url == null || url.isEmpty()) return;
        synchronized (lifecycle) {
            webAuthUrl = url;
        }
        notifyStatusChanged();
    }

    /**
     * 写入动态 WebSocket 心跳补丁与技能目录防轮询：
     * 纯本机模式彻底关闭心跳 (2147483647ms)，局域网模式 120s 防路由器断连；
     * 预建技能空目录与拉长技能轮询，杜绝上游 watchFile 100ms 疯狂空转。
     */
    public void ensureHeartbeatPatch() {
        try {
            File patchFile = new File(proot.getRootfsDir(), "root/.dsh/heartbeat-patch.yml");
            if (patchFile.getParentFile() != null) patchFile.getParentFile().mkdirs();
            int interval = config.isLanMode() ? 120_000 : 2147483647;
            String content = "- id: typert-gateway\n"
                    + "  config:\n"
                    + "    websocketHeartbeatIntervalMs: " + interval + "\n"
                    + "- id: skill-filesystem\n"
                    + "  config:\n"
                    + "    watchPollIntervalMs: 60000\n";
            Compat.write(patchFile, content.getBytes(StandardCharsets.UTF_8));

            // 预先补齐技能与 agents 空目录，使 Chokidar 挂入内核 inotify 原生事件，彻底杜绝 100ms 轮询
            String wd = config.getWorkdir();
            File wdDir = proot.containerFile(wd.startsWith("/") ? wd : "/root/" + wd);
            if (!wdDir.exists()) wdDir.mkdirs();
            new File(proot.getRootfsDir(), "root/.agents/skills").mkdirs();
            new File(proot.getRootfsDir(), "root/.dsh/skills").mkdirs();
            new File(wdDir, ".agents/skills").mkdirs();
            new File(wdDir, ".dsh/skills").mkdirs();

            // 深度破除异常中断死锁：清理 .credentials.yaml.lock 等遗留 lock 文件，防止 atomic-write 超时卡死
            File dshDir = new File(proot.getRootfsDir(), "root/.dsh");
            if (dshDir.isDirectory()) {
                File[] locks = dshDir.listFiles((dir, name) -> name.endsWith(".lock"));
                if (locks != null) {
                    for (File lk : locks) lk.delete();
                }
            }
        } catch (Throwable e) {
            Log.w("DSHA", "写入心跳补丁失败: " + e.getMessage());
        }
    }

    /**
     * 后台启动 dsh：先清残留进程（避免端口冲突），确保运行时与 rootfs 就绪后拉起 dsh web，
     * 独立线程捕获 BrowserAuth 鉴权链接。
     */
    public boolean startWeb(Consumer<String> onStatus) {
        return requestStart(onStatus, false, 0);
    }

    /** 用户手动点击「重启」：强制清除旧状态与旧进程，重新发起一次启动。 */
    public boolean restartWeb(Consumer<String> onStatus) {
        synchronized (lifecycle) {
            long generation = lifecycle.forceBeginRestart();
            webAuthUrl = "";
            lastKnownWebRunning = false;
            startupDiagnostics.begin(generation);
            notifyStatusChanged();
            try {
                io.execute(() -> {
                    if (!lifecycle.isCurrent(generation)) return;
                    startupDiagnostics.stage(generation, "停止旧服务，准备重启");
                    try {
                        webProc.stop();
                        Thread.sleep(200);
                    } catch (Throwable ignored) {}
                    startWeb(generation, onStatus);
                });
                return true;
            } catch (RuntimeException e) {
                startupDiagnostics.cancel(generation);
                lifecycle.finishStart(generation);
                reportStatus(generation, onStatus, "重启排队失败：" + e.getMessage());
                return false;
            }
        }
    }

    /** 看门狗不能撤销用户停止意图；检查与入队在同一把锁内完成。 */
    public boolean restartWebAutomatically(long expectedGeneration, Consumer<String> onStatus) {
        return requestStart(onStatus, true, expectedGeneration);
    }

    private boolean requestStart(Consumer<String> onStatus, boolean automatic, long expectedGeneration) {
        synchronized (lifecycle) {
            if (automatic && (expectedGeneration != lifecycle.generation()
                    || Thread.currentThread().isInterrupted())) return false;
            long generation = lifecycle.beginStart(automatic, hasStopSentinel());
            if (generation < 0) return false;
            webAuthUrl = "";
            lastKnownWebRunning = false;
            startupDiagnostics.begin(generation);
            notifyStatusChanged();
            try {
                io.execute(() -> startWeb(generation, onStatus));
                return true;
            } catch (RuntimeException e) {
                startupDiagnostics.cancel(generation);
                lifecycle.finishStart(generation);
                reportStatus(generation, onStatus, "启动排队失败：" + e.getMessage());
                return false;
            }
        }
    }

    private void startWeb(long generation, Consumer<String> onStatus) {
        boolean draining = false;
        Process startedProc = null;
        try {
            if (!lifecycle.isCurrent(generation)) return;
            com.deepseekharness.app.LanProxyService.stop();
            allowAlarm(false);
            com.deepseekharness.app.HarnessService.onCoreStopping();
            webProc.stop(); // 先清掉可能残留的 dsh，否则新进程撞 EADDRINUSE
            setFrozenState(false);
            if (!lifecycle.isCurrent(generation)) return;
            startupDiagnostics.stage(generation, "检查环境与依赖");

            if (!proot.isEnvironmentReady()) {
                startupDiagnostics.cancel(generation);
                lifecycle.finishStart(generation);
                reportStatus(generation, onStatus, "未检测到 KernelSU/Magisk 模块或未授予 Root 权限，请在模块管理器中刷入并授权！");
                return;
            }
            // 与设置页共用队列，并在 start.sh 前完成：默认开启及已保存状态不依赖旧环境变量。
            if (!GuardSettings.sync(ctx, config).get()) {
                throw new java.io.IOException("危险命令确认设置同步失败，请检查 Root 权限");
            }
            // 在任何启动尝试前解析私有模式。损坏不是关闭选项，绝不能继续。
            boolean restrictedRoot = config.isRestrictedRoot();
            try {
                com.deepseekharness.app.phone.PhoneControl.get(ctx).ensureChrootBridge();
            } catch (Throwable ignored) {}
            try {
                if (com.deepseekharness.app.HttpShellService.instance() == null) {
                    new com.deepseekharness.app.HttpShellService(ctx).start();
                }
            } catch (Throwable e) {
                Log.w("DSHA", "3095 桥启动失败: "
                        + com.deepseekharness.app.util.SensitiveData.redact(String.valueOf(e)));
            }

            if (!com.deepseekharness.app.HttpShellService.awaitApprovalBridge()) {
                throw new java.io.IOException("审批服务未就绪，拒绝降级启动，请检查 3095 设备桥");
            }
            // 等待桥选定实际 token 后再同步。最终协议与鉴权由 start.sh 从容器内核对。
            com.deepseekharness.app.HttpShellService.syncTokenToRootfsSync();
            startupDiagnostics.stage(generation, restrictedRoot
                    ? "启动 DSH（受限 Root）" : "启动 DSH（完整 Root，保留审批）");
            reportStatus(generation, onStatus, "正在拉起 KernelSU 原生守护进程 → 127.0.0.1:" + config.getPortInt() + "…");

            // 关键根治：启动前必须执行心跳补丁与补齐技能空目录，彻底消灭上游 100ms 暴力磁盘扫描与 2s WebSocket 心跳
            ensureHeartbeatPatch();

            String tasksetVal = config.getTaskset();
            boolean isGlobal = config.isBlockGuardGlobal();
            boolean isStorageGlobal = config.isStorageGlobalMount();
            boolean idleEnabled = config.isIdleFreezeEnabled();
            // 旧模块不会校验双模式或执行协议；只检查版本，绝不把旧阶段文件当用户选择。
            String guardReady = "grep -qx '# DSHA-GUARD-EXECUTION-2' /data/adb/dsha/scripts/start.sh"
                    + " && test -f /data/adb/dsha/scripts/storage-guard.sh"
                    + " && test -s /data/adb/dsha/rootfs/root/.dsh/.bridge_token";
            if (runFreezer(guardReady, 8, false) != WakeResult.OK) {
                throw new java.io.IOException("模块不支持受限 Root 模式或审批组件缺失，请同步更新模块和 APK");
            }
            String tsCmd = "mkdir -p /data/adb/dsha/run 2>/dev/null; "
                    + "echo " + ShellQuote.arg(tasksetVal) + " > /data/adb/dsha/run/taskset 2>/dev/null; "
                    + "echo '" + (isGlobal ? "1" : "0") + "' > /data/adb/dsha/run/block_guard_global 2>/dev/null; "
                    + "echo '" + (isStorageGlobal ? "1" : "0") + "' > /data/adb/dsha/run/storage_global_enabled 2>/dev/null; "
                    + idleFlagCommand(idleEnabled);
            if (runFreezer(tsCmd, 15, false) != WakeResult.OK) {
                throw new java.io.IOException("闲置冻结开关同步失败，请检查模块和 Root 授权");
            }

            // start.sh 自己按开关拉起守护；必须在 Host 首次发计划之前解除停服门禁。
            if (!lifecycle.isCurrent(generation)) return;
            if (idleEnabled) allowAlarm(true);
            String startCmd = "/data/adb/dsha/scripts/start.sh " + config.getPortInt()
                    + (tasksetVal.isEmpty() ? "" : " " + com.deepseekharness.app.util.ShellQuote.arg(tasksetVal));
            Process p = Runtime.getRuntime().exec(new String[]{
                    "su", "-mm", "-c", "exec " + startCmd
            });
            startedProc = p;
            synchronized (lifecycle) {
                if (!lifecycle.isCurrent(generation)) {
                    return;
                }
                activeStartProcess = p;
            }
            startupDiagnostics.stage(generation, "等待鉴权链接");
            Thread drainer = new Thread(() -> drainWebOutput(p, generation, onStatus), "dsh-drain");
            drainer.setDaemon(true);
            drainer.start();

            // 启动辅助轮询（如果 start.sh 标准输出未在首轮捕获，从日志继续抓取）
            pollWebAuthUrlIfEmpty(generation, onStatus);

            io.schedule(() -> {
                synchronized (lifecycle) {
                    if (lifecycle.finishStart(generation)) {
                        startupDiagnostics.cancel(generation);
                        reportStatus(generation, onStatus, "等待鉴权链接超时，可查看日志或手动重启");
                    }
                }
            }, 45, TimeUnit.SECONDS);
            draining = true;
        } catch (Exception e) {
            if (lifecycle.isCurrent(generation) && !draining) allowAlarm(false);
            Log.e("DSHA", "startWeb failed", e);
            startupDiagnostics.cancel(generation);
            lifecycle.finishStart(generation);
            reportStatus(generation, onStatus, "启动失败：" + e.getMessage());
        } finally {
            if (!draining) {
                if (startedProc != null) {
                    synchronized (lifecycle) {
                        if (activeStartProcess == startedProc) {
                            activeStartProcess = null;
                        }
                    }
                    destroyStartProcessAsync(startedProc);
                }
                if (lifecycle.finishStart(generation)) {
                    notifyStatusChanged();
                }
            }
        }
    }

    /** 读 dsh 进程输出：抓鉴权链接（宽松）、并把脱敏后的输出落到容器日志方便排查。 */
    private void drainWebOutput(Process p, long generation, Consumer<String> onStatus) {
        StringBuilder scan = new StringBuilder();
        com.deepseekharness.app.util.DshAuthLog safeLog = new com.deepseekharness.app.util.DshAuthLog();
        try (InputStream in = p.getInputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                scan.append(chunk);
                if (scan.length() > 64_384) scan.delete(0, scan.length() - 64_384);
                String url = null;
                synchronized (lifecycle) {
                    if (!lifecycle.isCurrent(generation)) continue;
                    String lines = safeLog.append(chunk);
                    appendHostLog(lines);
                    startupDiagnostics.output(generation, lines);
                    String parsedUrl = extractAuthUrl(scan.toString());
                    if (parsedUrl != null && !parsedUrl.isEmpty()) {
                        webAuthUrl = parsedUrl;
                        url = parsedUrl;
                    } else if (!webAuthUrl.isEmpty()) {
                        url = webAuthUrl;
                    }
                    if (url != null && lifecycle.isStarting()) {
                        startupDiagnostics.stage(generation, "服务已就绪，等待进入网页");
                        lifecycle.finishStart(generation);
                        reportStatus(generation, onStatus, "鉴权链接已就绪，点「进入对话」即可进入 dsh");
                    }
                }
                if (url != null) {
                    // LAN 模式：核心模块守护 3081 转发至 3080，APK 无需控制握手
                    if (config.isLanMode()) {
                        com.deepseekharness.app.LanProxyService.start(ctx);
                        reportStatus(generation, onStatus, "局域网服务已就绪：同网段设备可访问，启动页可复制地址");
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            synchronized (lifecycle) {
                if (activeStartProcess == p) {
                    activeStartProcess = null;
                }
                if (lifecycle.isCurrent(generation)) {
                    String lines = safeLog.finish();
                    appendHostLog(lines);
                    startupDiagnostics.output(generation, lines);
                }
            }
        }
        synchronized (lifecycle) {
            if (!lifecycle.isCurrent(generation)) return;
            if ("ksu_chroot".equals(proot.runtime().id())) {
                // start.sh 本身将 Node 放入后台后退出是正常行为，只要后台正在运行就不应判定为退出
                if (isWebRunning()) {
                    if (lifecycle.isStarting()) {
                        String finalUrl = webAuthUrl.isEmpty() ? extractAuthUrl(scan.toString()) : webAuthUrl;
                        if (finalUrl == null || finalUrl.isEmpty()) {
                            finalUrl = recoverRunningUrlSync();
                        }
                        if (finalUrl != null && !finalUrl.isEmpty()) {
                            webAuthUrl = finalUrl;
                            startupDiagnostics.stage(generation, "服务已就绪，等待进入网页");
                            lifecycle.finishStart(generation);
                            reportStatus(generation, onStatus, "鉴权链接已就绪，点「进入对话」即可进入 dsh");
                            if (config.isLanMode()) {
                                com.deepseekharness.app.LanProxyService.start(ctx);
                                reportStatus(generation, onStatus, "局域网服务已就绪：同网段设备可访问，启动页可复制地址");
                            }
                        }
                    }
                    return;
                }
            }
            boolean hadAuth = !webAuthUrl.isEmpty();
            webAuthUrl = "";
            lastKnownWebRunning = false;
            io.execute(() -> {
                if (lifecycle.isCurrent(generation)) allowAlarm(false);
            });
            startupDiagnostics.cancel(generation);
            lifecycle.finishStart(generation);
            com.deepseekharness.app.LanProxyService.stop(generation);
            String exitReason = "dsh 进程已退出" + (hadAuth ? "（鉴权后）" : "（鉴权前）");
            startupDiagnostics.output(generation, exitReason);
            startupDiagnostics.preserveFailure(new File(proot.getRootfsDir(), "root/dsh-web.log"), exitReason);
            reportStatus(generation, onStatus, hadAuth ? "dsh 进程已退出"
                    : "dsh 进程已退出且未打印鉴权链接，日志见 /root/dsh-web.log");
        }
    }

    /** 针对 ksu_chroot 后台守护进程的辅助轮询，防止 stdout 偶发截断遗漏 Token */
    private void pollWebAuthUrlIfEmpty(long generation, Consumer<String> onStatus) {
        new Thread(() -> {
            try {
                // 先等待 2.5 秒，让 start.sh 的标准输出先被 drainWebOutput 捕获，大部分情况直接命中
                Thread.sleep(2500);
            } catch (InterruptedException e) {
                return;
            }
            int targetPort = getPort();
            for (int i = 0; i < 6; i++) {
                synchronized (lifecycle) {
                    if (!lifecycle.isCurrent(generation)) return;
                    if (!webAuthUrl.isEmpty()) return;
                }
                try {
                    String grepCmd = "grep -o 'http://127\\.0\\.0\\.1:" + targetPort + "/?token=[^ ]*' /data/adb/dsha/run/dsh-web.log 2>/dev/null | tail -n 1 || grep -o 'http://127\\.0\\.0\\.1:[0-9]*/?token=[^ ]*' /data/adb/dsha/run/dsh-web.log 2>/dev/null | tail -n 1";
                    Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", grepCmd});
                    String out = new String(Compat.readAllBytes(p.getInputStream()), StandardCharsets.UTF_8).trim();
                    String url = extractAuthUrl(out);
                    if (url != null && !url.isEmpty()) {
                        synchronized (lifecycle) {
                            if (!lifecycle.isCurrent(generation)) return;
                            webAuthUrl = url;
                            startupDiagnostics.stage(generation, "服务已就绪，等待进入网页");
                            lifecycle.finishStart(generation);
                            reportStatus(generation, onStatus, "鉴权链接已就绪，点「进入对话」即可进入 dsh");
                        }
                        if (config.isLanMode()) {
                            com.deepseekharness.app.LanProxyService.start(ctx);
                        }
                        return;
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "dsh-url-poller").start();
    }

    /** 提取鉴权链接：先严格（官方输出行），失败再宽松（直接扫 URL）。 */
    private String extractAuthUrl(String output) {
        return DshAuthUrl.findAny(output);
    }

    /** 把 dsh 输出脱敏后落到容器内 /root/dsh-web.log（排查用，鉴权 token 不落盘）。 */
    private void appendHostLog(String chunk) {
        try {
            File log = new File(proot.getRootfsDir(), "root/dsh-web.log");
            if (log.getParentFile() != null) log.getParentFile().mkdirs();
            Compat.append(log, redactAuthUrl(chunk).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    /** 把鉴权 token 打码，避免落盘泄露。 */
    static String redactAuthUrl(String s) {
        return DshAuthUrl.redact(s);
    }

    /**
     * Java 侧直接做一次 BrowserAuth cookie 交换：GET 鉴权链接，取回 dsh-auth-* cookie。
     * 返回 {@code "name=value"} 或 null。用于 WebView 的确定性注入鉴权。
     * 只返回 cookie；局域网代理由 Web 启动流程单独管理。
     */
    public String exchangeDshAuthCookie() {
        return exchangeDshAuthCookie(lifecycle.generation());
    }

    private String exchangeDshAuthCookie(long generation) {
        String url;
        synchronized (lifecycle) {
            if (generation > 0 && !lifecycle.isCurrent(generation)) return null;
            url = webAuthUrl;
        }
        if (url == null || url.isEmpty()) {
            url = recoverRunningUrlSync();
        }
        if (url == null || url.isEmpty()) return null;

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(5000);
            conn.setRequestMethod("GET");
            conn.getResponseCode();
            String cookie = extractDshAuthCookie(conn.getHeaderFields());
            synchronized (lifecycle) {
                if (generation > 0 && !lifecycle.isCurrent(generation)) return null;
                // 纯净返回 cookie 供本地 WebView/RPC 注入，无需干预局域网代理
                return cookie;
            }
        } catch (Throwable e) {
            Log.w("DSHA", "exchangeDshAuthCookie failed: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 从 Set-Cookie 里挑 dsh-auth-* 那个 cookie（不假设它是第一个）。 */
    private static String extractDshAuthCookie(Map<String, List<String>> headers) {
        return DshAuthUrl.extractCookie(headers);
    }

    /** 保留清除环境等旧调用方的等待语义；页面和服务使用异步重载。 */
    public void stopWeb() {
        try {
            enqueueStop(null).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Log.w("DSHA", "等待停止失败", e);
        }
    }

    /** 立即禁用自动拉起，实际停止在共享队列执行，回调在后台线程。 */
    public void stopWeb(Consumer<String> onStatus) {
        enqueueStop(onStatus);
    }

    private Future<?> enqueueStop(Consumer<String> onStatus) {
        synchronized (lifecycle) {
            if (lifecycle.isStopping()) return stopTask;
            long previous = lifecycle.generation();
            startupDiagnostics.cancel(previous);
            long generation = lifecycle.beginStop();
            Process pendingStart = activeStartProcess;
            activeStartProcess = null;
            webAuthUrl = "";
            lastKnownWebRunning = false;
            lastStatusCheckMs = 0L;
            if (pendingStart != null) {
                destroyStartProcessAsync(pendingStart);
            }
            notifyStatusChanged();
            // 宿主直接写小标记，不等可能仍在解压/注册插件的串行任务。
            try {
                File sentinel = stopSentinel();
                if (sentinel.getParentFile().isDirectory()) sentinel.createNewFile();
            } catch (Exception e) {
                Log.w("DSHA", "写停止标记失败，将由停止脚本重试", e);
            }
            stopTask = io.submit(() -> {
                try {
                    allowAlarm(false);
                    com.deepseekharness.app.HarnessService.onCoreStopping();
                    webProc.stop(); // 委托原生模块 stop.sh 停止 Web。
                    com.deepseekharness.app.LanProxyService.stop(previous);
                    runFreezer(FREEZER + "stop", 8, false);
                    setFrozenState(false);
                } finally {
                    synchronized (lifecycle) {
                        lastKnownWebRunning = false;
                        webAuthUrl = "";
                        lifecycle.finishStop(generation);
                        reportStatus(generation, onStatus, "停止操作已完成");
                    }
                    notifyStatusChanged();
                }
            });
            return stopTask;
        }
    }

    /** 异步终止仍在运行的 start.sh 宿主进程，避免在主线程或 lifecycle 锁内阻塞。 */
    private static void destroyStartProcessAsync(Process proc) {
        Thread killer = new Thread(() -> {
            try {
                proc.destroy();
                if (!proc.waitFor(150, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (Throwable ignored) {
                try { proc.destroyForcibly(); } catch (Throwable ignored2) {}
            }
        }, "dsh-cancel-start");
        killer.setDaemon(true);
        killer.start();
    }

    private File stopSentinel() {
        return new File(proot.getRootfsDir(), WebProcSel.pidFileRel(WebProcSel.STOP_SENTINEL));
    }

    private boolean hasStopSentinel() { return stopSentinel().exists(); }
    public boolean isStarting() { return lifecycle.isStarting(); }
    public boolean isRestarting() { return lifecycle.isRestarting(); }
    public boolean isStopping() { return lifecycle.isStopping(); }
    public boolean isUserStopped() { return lifecycle.isUserStopped(); }

    public boolean canAutoRestart() {
        synchronized (lifecycle) {
            return lifecycle.canAutoStart(hasStopSentinel());
        }
    }

    /** 发布前检查代次；UI 入队后还要再检查，防主线程消费到旧消息。 */
    private void reportStatus(long generation, Consumer<String> onStatus, String message) {
        synchronized (lifecycle) {
            if (!lifecycle.isCurrent(generation)) return;
            if (onStatus != null) {
                DiagnosticLog.record(ctx, "WEB_START_STOP", message);
                try {
                    onStatus.accept(message);
                } catch (RuntimeException e) {
                    Log.w("DSHA", "启动状态回调失败", e);
                }
            }
            // 无页面回调的启动入口也必须发布最终状态，不能依赖诊断通知早于 finishStart 的时序。
            notifyStatusChanged();
        }
    }

    /** 当前 dsh 代次号（供 LAN 代理 / 配置页开关联动）。 */
    public long getWebGeneration() {
        return lifecycle.generation();
    }

    /** 撤销 App 私有目录的离线解压标记，不自动触发重新解压。 */
    public void resetExtraction() {
        proot.markNotExtracted();
    }

    /** 原生 Chroot 冒烟测试，返回诊断文本。 */
    public String smokeTest() {
        return proot.smokeTest();
    }

    private static String idleFlagCommand(boolean enabled) {
        return enabled ? "touch " + IDLE_FLAG
                : "rm -f " + IDLE_FLAG + " /data/adb/dsha/rootfs/root/.dsh/idle_freeze_enabled";
    }

    private void allowAlarm(boolean enabled) {
        try {
            if (enabled) FreezeAlarmReceiver.enable(ctx);
            else FreezeAlarmReceiver.disable(ctx);
        } catch (RuntimeException error) {
            Log.w("DSHA", "未能同步静默唤醒开关");
        }
    }

    /** 与核心启停共用串行队列。连续切换时，过时的任务不能重启守护或覆盖新设置。 */
    public void applyIdleFreeze(boolean enabled) {
        config.setIdleFreezeEnabled(enabled);
        io.execute(() -> {
            if (config.isIdleFreezeEnabled() != enabled) return;
            boolean active = enabled && !isStopping() && !isUserStopped();
            allowAlarm(active);
            String command = idleFlagCommand(enabled);
            if (active) command += " && " + FREEZER + "start";
            if (!enabled) command += " && " + FREEZER + "stop";
            if (runFreezer(command, 8, false) == WakeResult.OK) {
                if (!enabled) setFrozenState(false);
            } else {
                Log.w("DSHA", "闲置冻结开关未同步至模块，请检查 Root 授权");
            }
        });
    }

    private static final ExecutorService screenIo = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "dsha-screen"));
    private static final java.util.concurrent.atomic.AtomicLong screenSequence =
            new java.util.concurrent.atomic.AtomicLong();

    public boolean shouldReportScreen() {
        return config.isIdleFreezeEnabled() && !isFrozen && !isUserStopped() && !isStopping()
                && (lastKnownWebRunning || !webAuthUrl.isEmpty());
    }

    /** 屏幕广播或息屏期间任务结束时，短时后台通知脚本，不在 APK 申请准备锁。 */
    public void reportScreen(boolean on, Runnable finished) {
        // 不能假设下一次进入前一定会收到脚本的冻结广播。
        if (!on) nextTouchCheckMs = 0;
        long sequence = screenSequence.incrementAndGet();
        screenIo.execute(() -> {
            try {
                if (sequence != screenSequence.get() || !shouldReportScreen()) return;
                if (runFreezer(FREEZER + (on ? "screen-on" : "screen-off"), 3, false) != WakeResult.OK) {
                    Log.w("DSHA", "屏幕状态通知失败，暂用守护脚本巡检");
                }
            } finally {
                finished.run();
            }
        });
    }

    public enum WakeResult { OK, STOPPED, NO_RECEIPT, FAILED }
    private static final Object wakeMonitor = new Object();
    private static CompletableFuture<WakeResult> waking;

    public boolean shouldCheckWake() {
        return (isFrozen || config.isIdleFreezeEnabled()) && !isStopping() && !isUserStopped();
    }

    /** 仅限流已打开抽屉的连续触摸；显式进入、重新拉出和切回本机不受此缓存影响。 */
    public boolean shouldCheckTouchWake() {
        return android.os.SystemClock.elapsedRealtime() >= nextTouchCheckMs && shouldCheckWake();
    }

    public void resumeIfFrozen() {
        resumeIfFrozen("App界面交互唤醒");
    }

    public void resumeIfFrozen(String trigger) {
        resumeIfFrozen(trigger, null);
    }

    /** 仅供明确的进入操作；重复请求共用同一次脚本复核，不靠 su 返回或缓存推断成功。 */
    public void resumeIfFrozen(String trigger, Consumer<WakeResult> complete) {
        long generation = getWebGeneration();
        CompletableFuture<WakeResult> result;
        synchronized (wakeMonitor) {
            if (waking == null || waking.isDone()) {
                if (!shouldCheckWake()) {
                    if (complete != null) uiHandler.post(() -> complete.accept(
                            isStopping() || isUserStopped() ? WakeResult.STOPPED : WakeResult.OK));
                    return;
                }
                // 来源仅用于日志，不允许多行内容或 Shell 展开。
                String label = trigger == null ? "App交互" : trigger.replaceAll("[\\p{Cntrl}|]", " ");
                String arg = ShellQuote.arg(label.substring(0, Math.min(64, label.length())));
                // 不设轮询。亮屏期间即使冻结广播丢失，保留在前台的抽屉也能在触摸时重新核验。
                nextTouchCheckMs = android.os.SystemClock.elapsedRealtime() + 60_000L;
                waking = CompletableFuture.supplyAsync(() -> {
                    if (isUserStopped() || isStopping() || generation != getWebGeneration()) return WakeResult.FAILED;
                    WakeResult outcome = runFreezer(FREEZER + "wake " + arg, 8, true);
                    if (generation != getWebGeneration()) return WakeResult.FAILED;
                    if (outcome == WakeResult.OK || outcome == WakeResult.STOPPED) {
                        lastKnownWebRunning = outcome == WakeResult.OK;
                        setFrozenState(false);
                    } else {
                        // 旧脚本没有 stdout，只允许原本的显式打开流程，不据此清除冻结提示。
                        if (outcome == WakeResult.FAILED || isFrozen) {
                            nextTouchCheckMs = Math.min(nextTouchCheckMs, android.os.SystemClock.elapsedRealtime() + 5_000L);
                        }
                        Log.w("DSHA", "未确认冻结脚本的唤醒回执");
                    }
                    return outcome;
                });
            }
            result = waking;
        }
        if (complete != null) result.whenComplete((value, error) -> uiHandler.post(() ->
                complete.accept(error == null && generation == getWebGeneration() ? value : WakeResult.FAILED)));
    }

    /**
     * 获取当前休眠冻结状态：
     * 1: 休眠冻结中 (SIGSTOP 挂起)
     * 0: 正常运行中
     * -1: 核心未运行
     */
    public int getFreezeState() {
        if (isFrozen) {
            return 1;
        }
        if (isWebRunning()) {
            return 0;
        }
        return -1;
    }

    /** 手动触发休眠测试 (执行 freeze-now) */
    public void testFreeze(java.util.function.Consumer<Boolean> callback) {
        new Thread(() -> {
            boolean finalSuccess = runFreezer(FREEZER + "freeze-now", 15, true) == WakeResult.OK;
            if (finalSuccess) setFrozenState(true);
            uiHandler.post(() -> {
                notifyStatusChanged();
                if (callback != null) callback.accept(finalSuccess);
            });
        }, "dsha-test-freeze").start();
    }

    /** 手动触发解冻测试 (执行 wake) */
    public void testWake(java.util.function.Consumer<Boolean> callback) {
        new Thread(() -> {
            WakeResult result = runFreezer(FREEZER + "wake 详细配置页测试解冻按钮", 8, true);
            if (result == WakeResult.OK || result == WakeResult.STOPPED) setFrozenState(false);
            boolean finalSuccess = result == WakeResult.OK;
            uiHandler.post(() -> {
                notifyStatusChanged();
                if (callback != null) callback.accept(finalSuccess);
            });
        }, "dsha-test-wake").start();
    }

    static WakeResult freezeReceipt(int exit, String text) {
        return exit == 0 && text.trim().matches("OK: Frozen PID (?:[2-9]|[1-9][0-9]{1,6})")
                ? WakeResult.OK : WakeResult.FAILED;
    }

    static WakeResult wakeReceipt(int exit, String text) {
        String receipt = text.trim();
        if (exit == 0 && "OK: wake".equals(receipt)) return WakeResult.OK;
        if (exit == 0 && receipt.isEmpty()) return WakeResult.NO_RECEIPT;
        if (exit != 0 && "ERR: stopped".equals(receipt)) return WakeResult.STOPPED;
        return WakeResult.FAILED;
    }

    private WakeResult runFreezer(String command, int seconds, boolean needReceipt) {
        Process process = null;
        File output = null;
        try {
            // 守护进程可能继承描述符；读短回执文件，不等后台进程关闭 stdout。
            File discard = new File("/dev/null");
            if (needReceipt) output = File.createTempFile("freezer-", ".ack", ctx.getCacheDir());
            process = new ProcessBuilder("su", "-c", command)
                    .redirectOutput(needReceipt ? output : discard).redirectError(discard).start();
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) return WakeResult.FAILED;
            int exit = process.exitValue();
            if (!needReceipt) return exit == 0 ? WakeResult.OK : WakeResult.FAILED;
            if (output.length() > 128) return WakeResult.FAILED;
            String receipt = new String(Compat.readAllBytes(output), StandardCharsets.UTF_8);
            return command.equals(FREEZER + "freeze-now") ? freezeReceipt(exit, receipt) : wakeReceipt(exit, receipt);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return WakeResult.FAILED;
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (output != null) output.delete();
        }
    }

    public static String getLanAddress() {
        try {
            java.util.List<com.deepseekharness.app.util.LanAddressPolicy.Candidate> candidates =
                    new java.util.ArrayList<>();
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String ifName = ni.getName() == null ? "" : ni.getName();
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (!(a instanceof java.net.Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    candidates.add(new com.deepseekharness.app.util.LanAddressPolicy.Candidate(
                            ifName, ip, a.isLoopbackAddress()));
                }
            }
            return com.deepseekharness.app.util.LanAddressPolicy.select(candidates);
        } catch (Exception ignored) {
        }
        return null;
    }
}
